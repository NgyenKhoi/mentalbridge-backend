import {
  ConflictException,
  Injectable,
  ServiceUnavailableException,
  type OnApplicationShutdown,
} from "@nestjs/common";
import { MongoClient, type Collection } from "mongodb";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import type {
  CheckInCommand,
  CheckInRevision,
  EmotionCheckInDocument,
  EmotionCheckInRepository,
} from "./emotion-check-in.types.js";

@Injectable()
export class MongoEmotionCheckInRepository
  implements EmotionCheckInRepository, OnApplicationShutdown
{
  private readonly client: MongoClient;
  private readonly collection: Collection<EmotionCheckInDocument>;

  constructor(configuration: Configuration) {
    this.client = new MongoClient(configuration.MONGODB_URI, {
      connectTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
      serverSelectionTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
    });
    this.collection = this.client
      .db(configuration.MONGODB_DATABASE)
      .collection<EmotionCheckInDocument>("emotion_check_ins");
  }

  private async values(): Promise<Collection<EmotionCheckInDocument>> {
    try {
      await this.client.connect();
      return this.collection;
    } catch (error) {
      throw new ServiceUnavailableException({ cause: error });
    }
  }

  async onApplicationShutdown(): Promise<void> {
    await this.client.close();
  }

  async create(value: EmotionCheckInDocument) {
    try {
      await (await this.values()).insertOne(value);
      return value;
    } catch (error) {
      if ((error as { code?: number }).code === 11_000)
        throw new ConflictException();
      throw error;
    }
  }

  async find(ownerAccountId: string, localDate: string) {
    return (await this.values()).findOne({ ownerAccountId, localDate });
  }

  async findByCommand(ownerAccountId: string, keyHash: string) {
    return (await this.values()).findOne({
      ownerAccountId,
      "commands.keyHash": keyHash,
    });
  }

  async list(ownerAccountId: string, limit: number, before?: string) {
    const rows = await (
      await this.values()
    )
      .find({
        ownerAccountId,
        deleted: false,
        ...(before ? { localDate: { $lt: before } } : {}),
      })
      .sort({ localDate: -1 })
      .hint("emotion_check_ins_owner_history_idx")
      .limit(limit + 1)
      .toArray();
    return { rows: rows.slice(0, limit), hasMore: rows.length > limit };
  }

  async progressSnapshot(
    ownerAccountId: string,
    startLocalDate: string,
    endLocalDate: string,
  ) {
    const result = await (
      await this.values()
    )
      .aggregate<{
        dates: { localDate: string }[];
        rows: EmotionCheckInDocument[];
      }>(
        [
          { $match: { ownerAccountId, deleted: false } },
          {
            $facet: {
              dates: [
                { $sort: { localDate: 1 } },
                { $project: { _id: 0, localDate: 1 } },
              ],
              rows: [
                {
                  $match: {
                    localDate: {
                      $gte: startLocalDate,
                      $lte: endLocalDate,
                    },
                  },
                },
                { $sort: { localDate: -1 } },
              ],
            },
          },
        ],
        { hint: "emotion_check_ins_owner_history_idx" },
      )
      .next();
    return {
      dates: result?.dates.map((row) => row.localDate) ?? [],
      rows: result?.rows ?? [],
    };
  }

  async update(
    ownerAccountId: string,
    localDate: string,
    expectedRevision: number,
    revision: CheckInRevision,
    command: CheckInCommand,
  ) {
    return (await this.values()).findOneAndUpdate(
      {
        ownerAccountId,
        localDate,
        deleted: false,
        currentRevision: expectedRevision,
        "commands.keyHash": { $ne: command.keyHash },
      },
      {
        $inc: { currentRevision: 1 },
        $set: { updatedAt: command.recordedAt },
        $push: { revisions: revision, commands: command },
      },
      { returnDocument: "after" },
    );
  }

  async tombstone(
    ownerAccountId: string,
    localDate: string,
    deletedAt: Date,
    purgeAfter: Date,
    command: CheckInCommand,
  ) {
    return (await this.values()).findOneAndUpdate(
      {
        ownerAccountId,
        localDate,
        deleted: false,
        "commands.keyHash": { $ne: command.keyHash },
      },
      {
        $set: {
          deleted: true,
          deletedAt,
          purgeAfter,
          updatedAt: deletedAt,
          revisions: [],
        },
        $push: { commands: command },
      },
      { returnDocument: "after" },
    );
  }
}
