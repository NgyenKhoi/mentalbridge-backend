import {
  Injectable,
  ServiceUnavailableException,
  type OnApplicationShutdown,
} from "@nestjs/common";
import { Binary, MongoClient, type Collection, type Filter } from "mongodb";
import { createDecipheriv } from "node:crypto";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import type { Entry, Revision } from "../journals/journal.types.js";
import type { LongitudinalAnalysisRoute } from "../model-routing/model-routing.js";
import type { LongitudinalPromptSource } from "../prompts/longitudinal.js";
import {
  type LongitudinalAnalysisJob,
  type LongitudinalAnalysisRepository,
  type LongitudinalAnalysisResult,
  type LongitudinalPeriod,
  type LongitudinalSourceLoad,
  type LongitudinalSourceRevision,
  type LongitudinalTerminalReason,
  SourceLimitExceededError,
} from "./longitudinal-analysis.types.js";

const MAX_SOURCES_PER_PERIOD = 50;

const binaryBuffer = (value: Buffer | Binary): Buffer =>
  Buffer.isBuffer(value) ? value : Buffer.from(value.buffer);

@Injectable()
export class MongoLongitudinalAnalysisRepository
  implements LongitudinalAnalysisRepository, OnApplicationShutdown
{
  private readonly client: MongoClient;
  private readonly jobs: Collection<LongitudinalAnalysisJob>;
  private readonly results: Collection<LongitudinalAnalysisResult>;
  private readonly journals: Collection<Entry>;

  constructor(private readonly configuration: Configuration) {
    this.client = new MongoClient(configuration.MONGODB_URI, {
      connectTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
      serverSelectionTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
    });
    const database = this.client.db(configuration.MONGODB_DATABASE);
    this.jobs = database.collection<LongitudinalAnalysisJob>(
      "longitudinal_analysis_jobs",
    );
    this.results = database.collection<LongitudinalAnalysisResult>(
      "journal_longitudinal_analysis_results",
    );
    this.journals = database.collection<Entry>("journal_entries");
  }

  private async connect(): Promise<void> {
    try {
      await this.client.connect();
    } catch (error) {
      throw new ServiceUnavailableException({ cause: error });
    }
  }

  async onApplicationShutdown(): Promise<void> {
    await this.client.close();
  }

  async findByKey(ownerAccountId: string, keyHash: string) {
    await this.connect();
    return this.jobs.findOne({ ownerAccountId, keyHash });
  }

  async create(job: LongitudinalAnalysisJob) {
    await this.connect();
    await this.jobs.insertOne(job);
    return job;
  }

  async findOwned(ownerAccountId: string, jobId: string) {
    await this.connect();
    return this.jobs.findOne({ _id: jobId, ownerAccountId });
  }

  async findResult(jobId: string) {
    await this.connect();
    return this.results.findOne({ jobId });
  }

  async findResultByAnalysisId(ownerAccountId: string, analysisId: string) {
    await this.connect();
    return this.results.findOne({ analysisId, userId: ownerAccountId });
  }

  async selectSources(
    ownerAccountId: string,
    previousPeriod: LongitudinalPeriod,
    currentPeriod: LongitudinalPeriod,
    excludedJournalIds: readonly string[],
  ) {
    await this.connect();
    const select = async (
      period: LongitudinalPeriod,
      label: LongitudinalSourceRevision["period"],
    ): Promise<LongitudinalSourceRevision[]> => {
      const rows = await this.journals
        .find({
          ownerAccountId,
          deleted: false,
          occurredAt: { $gte: period.startAt, $lt: period.endAt },
          ...(excludedJournalIds.length === 0
            ? {}
            : { _id: { $nin: [...excludedJournalIds] } }),
        })
        .project<Pick<Entry, "_id" | "currentRevision" | "occurredAt">>({
          _id: 1,
          currentRevision: 1,
          occurredAt: 1,
        })
        .sort({ occurredAt: 1, _id: 1 })
        .limit(MAX_SOURCES_PER_PERIOD + 1)
        .toArray();
      if (rows.length > MAX_SOURCES_PER_PERIOD)
        throw new SourceLimitExceededError();
      return rows.map((row) => ({
        journalId: row._id,
        journalRevision: row.currentRevision,
        period: label,
        occurredAt: row.occurredAt,
      }));
    };
    const [previous, current] = await Promise.all([
      select(previousPeriod, "PREVIOUS"),
      select(currentPeriod, "CURRENT"),
    ]);
    return [...previous, ...current];
  }

  async loadSources(
    ownerAccountId: string,
    sources: readonly LongitudinalSourceRevision[],
    authorize: () => Promise<boolean>,
  ): Promise<LongitudinalSourceLoad> {
    await this.connect();
    if (sources.length === 0) return { state: "CURRENT", sources: [] };
    const journals = await this.journals
      .find({
        ownerAccountId,
        _id: { $in: sources.map((source) => source.journalId) },
      })
      .project<
        Pick<Entry, "_id" | "currentRevision" | "deleted" | "revisions">
      >({ currentRevision: 1, deleted: 1, revisions: { $slice: -1 } })
      .toArray();
    if (!(await authorize())) return { state: "UNAUTHORIZED" };
    const byId = new Map(journals.map((journal) => [journal._id, journal]));
    const promptSources: LongitudinalPromptSource[] = [];
    for (const source of sources) {
      const journal = byId.get(source.journalId);
      if (!journal || journal.deleted) return { state: "SOURCE_DELETED" };
      if (journal.currentRevision !== source.journalRevision)
        return { state: "SOURCE_REVISION_CHANGED" };
      const revision = journal.revisions.find(
        (candidate) => candidate.revision === source.journalRevision,
      );
      if (!revision) return { state: "SOURCE_REVISION_CHANGED" };
      promptSources.push({
        journalId: source.journalId,
        journalRevision: source.journalRevision,
        period: source.period,
        occurredAt: source.occurredAt.toISOString(),
        text: this.decrypt(ownerAccountId, source.journalId, revision),
      });
    }
    return { state: "CURRENT", sources: promptSources };
  }

  private decrypt(
    ownerAccountId: string,
    journalId: string,
    revision: Revision,
  ): string {
    try {
      const decipher = createDecipheriv(
        "aes-256-gcm",
        this.configuration.JOURNAL_ENCRYPTION_KEY,
        binaryBuffer(revision.content.iv),
      );
      decipher.setAAD(
        Buffer.from(
          `${ownerAccountId}:${journalId}:${String(revision.revision)}`,
        ),
      );
      decipher.setAuthTag(binaryBuffer(revision.content.tag));
      return Buffer.concat([
        decipher.update(binaryBuffer(revision.content.ciphertext)),
        decipher.final(),
      ]).toString("utf8");
    } catch (error) {
      throw new ServiceUnavailableException({ cause: error });
    }
  }

  async claim(
    workerId: string,
    now: Date,
    leaseExpiresAt: Date,
    jobId?: string,
    activeJobIds: readonly string[] = [],
  ) {
    await this.connect();
    const filter: Filter<LongitudinalAnalysisJob> = {
      _id: { ...(jobId ? { $eq: jobId } : {}), $nin: [...activeJobIds] },
      $or: [
        { status: "QUEUED", nextAttemptAt: { $lte: now } },
        { status: "RUNNING", leaseExpiresAt: { $lte: now } },
      ],
    };
    return this.jobs.findOneAndUpdate(
      filter,
      {
        $set: {
          status: "RUNNING",
          leaseOwner: workerId,
          leaseExpiresAt,
          updatedAt: now,
        },
      },
      { returnDocument: "after", sort: { nextAttemptAt: 1, createdAt: 1 } },
    );
  }

  async beginAttempt(
    jobId: string,
    workerId: string,
    now: Date,
    leaseExpiresAt: Date,
  ) {
    await this.connect();
    return this.jobs.findOneAndUpdate(
      {
        _id: jobId,
        status: "RUNNING",
        leaseOwner: workerId,
        attemptCount: { $lt: 2 },
      },
      { $inc: { attemptCount: 1 }, $set: { leaseExpiresAt, updatedAt: now } },
      { returnDocument: "after" },
    );
  }

  async assignRoute(
    jobId: string,
    workerId: string,
    route: LongitudinalAnalysisRoute,
    now: Date,
  ) {
    await this.connect();
    return this.jobs.findOneAndUpdate(
      {
        _id: jobId,
        status: "RUNNING",
        leaseOwner: workerId,
        $or: [{ route: null }, { route: { $exists: false } }],
      },
      { $set: { route, updatedAt: now } },
      { returnDocument: "after" },
    );
  }

  async requeue(jobId: string, workerId: string, now: Date) {
    await this.connect();
    await this.jobs.updateOne(
      { _id: jobId, status: "RUNNING", leaseOwner: workerId },
      {
        $set: {
          status: "QUEUED",
          nextAttemptAt: now,
          leaseOwner: null,
          leaseExpiresAt: null,
          updatedAt: now,
        },
      },
    );
  }

  async fail(
    jobId: string,
    workerId: string,
    reason: LongitudinalTerminalReason,
    now: Date,
  ) {
    await this.connect();
    await this.jobs.updateOne(
      { _id: jobId, status: "RUNNING", leaseOwner: workerId },
      {
        $set: {
          status: "FAILED",
          terminalReason: reason,
          leaseOwner: null,
          leaseExpiresAt: null,
          updatedAt: now,
          completedAt: now,
        },
      },
    );
  }

  async succeed(
    job: LongitudinalAnalysisJob,
    workerId: string,
    result: LongitudinalAnalysisResult,
    now: Date,
  ) {
    await this.connect();
    try {
      await this.results.insertOne(result);
    } catch (error) {
      if ((error as { code?: number }).code !== 11_000) throw error;
    }
    const completed = await this.jobs.updateOne(
      { _id: job._id, status: "RUNNING", leaseOwner: workerId },
      {
        $set: {
          status: "SUCCEEDED",
          resultId: result.analysisId,
          leaseOwner: null,
          leaseExpiresAt: null,
          updatedAt: now,
          completedAt: now,
        },
      },
    );
    if (completed.matchedCount === 0)
      await this.results.deleteOne({ _id: result._id });
  }
}
