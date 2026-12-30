import {
  ConflictException,
  Injectable,
  ServiceUnavailableException,
} from "@nestjs/common";
import type { OnApplicationShutdown } from "@nestjs/common";
import {
  type ClientSession,
  MongoClient,
  type Collection,
  type Filter,
} from "mongodb";
import {
  loadConfiguration,
  type ServiceConfiguration as Configuration,
} from "../configuration/configuration.js";
import type {
  Entry,
  JournalCursor,
  JournalStore,
  MutationCommand,
  Revision,
} from "./journal.types.js";

@Injectable()
export class MongoJournalStore implements JournalStore, OnApplicationShutdown {
  private readonly client: MongoClient;
  private readonly collection: Collection<Entry>;
  private readonly analysisJobs: Collection<{
    _id: string;
    ownerAccountId: string;
    journalId: string;
  }>;
  private readonly analysisResults: Collection<{
    userId: string;
    entryId: string;
  }>;
  private readonly longitudinalAnalysisJobs: Collection<{
    _id: string;
    ownerAccountId: string;
    sourceJournalRevisions: { journalId: string }[];
  }>;
  private readonly longitudinalAnalysisResults: Collection<{
    userId: string;
    sourceJournalRevisions: { journalId: string }[];
  }>;
  constructor(configuration: Configuration = loadConfiguration()) {
    this.client = new MongoClient(configuration.MONGODB_URI, {
      connectTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
      serverSelectionTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
    });
    const database = this.client.db(configuration.MONGODB_DATABASE);
    this.collection = database.collection<Entry>("journal_entries");
    this.analysisJobs = database.collection<{
      _id: string;
      ownerAccountId: string;
      journalId: string;
    }>("analysis_jobs");
    this.analysisResults = database.collection("journal_analysis_results");
    this.longitudinalAnalysisJobs = database.collection(
      "longitudinal_analysis_jobs",
    );
    this.longitudinalAnalysisResults = database.collection(
      "journal_longitudinal_analysis_results",
    );
  }
  private async entries() {
    try {
      await this.client.connect();
      return this.collection;
    } catch (error) {
      throw new ServiceUnavailableException({ cause: error });
    }
  }
  async onApplicationShutdown() {
    await this.client.close();
  }
  async create(entry: Entry) {
    try {
      await (await this.entries()).insertOne(entry);
      return entry;
    } catch (error) {
      if ((error as { code?: number }).code === 11_000)
        throw new ConflictException();
      throw error;
    }
  }
  async find(ownerAccountId: string, id: string) {
    return (await this.entries()).findOne({ _id: id, ownerAccountId });
  }
  async findByClientId(ownerAccountId: string, id: string) {
    return (await this.entries()).findOne({
      clientEntryId: id,
      ownerAccountId,
    });
  }
  async findByCommand(ownerAccountId: string, keyHash: string) {
    return (await this.entries()).findOne({
      ownerAccountId,
      "commands.keyHash": keyHash,
    });
  }
  async list(ownerAccountId: string, limit: number, cursor?: JournalCursor) {
    const cursorFilter: Filter<Entry> = cursor
      ? {
          $or: [
            {
              "cursor.sortOccurredAt": { $lt: cursor.sortOccurredAt },
            },
            {
              "cursor.sortOccurredAt": cursor.sortOccurredAt,
              "cursor.sortCreatedAt": { $lt: cursor.sortCreatedAt },
            },
            {
              "cursor.sortOccurredAt": cursor.sortOccurredAt,
              "cursor.sortCreatedAt": cursor.sortCreatedAt,
              "cursor.entryId": { $gt: cursor.entryId },
            },
          ],
        }
      : {};
    const rows = await (
      await this.entries()
    )
      .find({
        ownerAccountId,
        deleted: false,
        ...cursorFilter,
      })
      .project<Entry>({ revisions: { $slice: -1 } })
      .sort({
        "cursor.sortOccurredAt": -1,
        "cursor.sortCreatedAt": -1,
        "cursor.entryId": 1,
      })
      .hint("journal_entries_owner_cursor_idx")
      .limit(limit + 1)
      .toArray();
    return { rows: rows.slice(0, limit), hasMore: rows.length > limit };
  }
  async revise(
    ownerAccountId: string,
    id: string,
    expectedRevision: number,
    revision: Revision,
    tags: string[],
    analysisState: Entry["analysisState"],
    command: MutationCommand,
  ) {
    return (await this.entries()).findOneAndUpdate(
      {
        _id: id,
        ownerAccountId,
        deleted: false,
        currentRevision: expectedRevision,
        "commands.keyHash": { $ne: command.keyHash },
      },
      {
        $set: { tags, updatedAt: command.recordedAt, analysisState },
        $inc: { currentRevision: 1 },
        $push: {
          revisions: revision,
          commands: command,
        },
      },
      { returnDocument: "after" },
    );
  }
  async tombstone(
    ownerAccountId: string,
    id: string,
    deletedAt: Date,
    command: MutationCommand,
  ) {
    const entries = await this.entries();
    return this.client.withSession((session) =>
      session.withTransaction(async () => {
        const deleted = await entries.findOneAndUpdate(
          {
            _id: id,
            ownerAccountId,
            deleted: false,
            "commands.keyHash": { $ne: command.keyHash },
          },
          {
            $set: {
              deleted: true,
              deletedAt,
              deletedBy: ownerAccountId,
              tombstoneReason: "owner_deleted",
              updatedAt: deletedAt,
            },
            $push: { commands: command },
          },
          { returnDocument: "after", session },
        );
        if (deleted) await this.deleteAnalyses(ownerAccountId, id, session);
        return deleted;
      }),
    );
  }
  async deleteAnalyses(
    ownerAccountId: string,
    id: string,
    session?: ClientSession,
  ) {
    await this.entries();
    const options = session ? { session } : {};
    // Jobs go first: a result stored after this finds no job and removes itself.
    await this.analysisJobs.deleteMany(
      { ownerAccountId, journalId: id },
      options,
    );
    await this.analysisResults.deleteMany(
      { userId: ownerAccountId, entryId: id },
      options,
    );
    await this.longitudinalAnalysisJobs.deleteMany(
      { ownerAccountId, "sourceJournalRevisions.journalId": id },
      options,
    );
    await this.longitudinalAnalysisResults.deleteMany(
      { userId: ownerAccountId, "sourceJournalRevisions.journalId": id },
      options,
    );
  }
}
