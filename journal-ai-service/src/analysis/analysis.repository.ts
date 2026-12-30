import {
  Injectable,
  ServiceUnavailableException,
  type OnApplicationShutdown,
} from "@nestjs/common";
import { Binary, MongoClient, type Collection, type Filter } from "mongodb";
import { createDecipheriv } from "node:crypto";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import type { Entry, Revision } from "../journals/journal.types.js";
import type { AnalysisRoute } from "../model-routing/model-routing.js";
import type {
  AnalysisJob,
  AnalysisRepository,
  AnalysisResult,
  AnalysisTerminalReason,
} from "./analysis.types.js";

const binaryBuffer = (value: Buffer | Binary): Buffer =>
  Buffer.isBuffer(value) ? value : Buffer.from(value.buffer);

@Injectable()
export class MongoAnalysisRepository
  implements AnalysisRepository, OnApplicationShutdown
{
  private readonly client: MongoClient;
  private readonly jobs: Collection<AnalysisJob>;
  private readonly results: Collection<AnalysisResult>;
  private readonly journals: Collection<Entry>;
  private readonly configuration: Configuration;

  constructor(configuration: Configuration) {
    this.client = new MongoClient(configuration.MONGODB_URI, {
      connectTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
      serverSelectionTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
    });
    const database = this.client.db(configuration.MONGODB_DATABASE);
    this.jobs = database.collection<AnalysisJob>("analysis_jobs");
    this.results = database.collection<AnalysisResult>(
      "journal_analysis_results",
    );
    this.journals = database.collection<Entry>("journal_entries");
    this.configuration = configuration;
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

  async create(job: AnalysisJob) {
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

  async source(
    ownerAccountId: string,
    journalId: string,
    revisionNumber: number,
    authorize: () => Promise<boolean>,
  ) {
    await this.connect();
    const journal = await this.journals.findOne({
      _id: journalId,
      ownerAccountId,
    });
    if (!journal) return { state: "MISSING" as const };
    if (journal.deleted) return { state: "DELETED" as const };
    if (journal.currentRevision !== revisionNumber)
      return { state: "STALE" as const };
    const revision = journal.revisions.find(
      (candidate: Revision) => candidate.revision === revisionNumber,
    );
    if (!revision) return { state: "MISSING" as const };
    if (!(await authorize())) return { state: "UNAUTHORIZED" as const };
    return {
      state: "CURRENT" as const,
      text: this.decrypt(ownerAccountId, journalId, revision),
    };
  }

  private decrypt(
    ownerAccountId: string,
    journalId: string,
    revision: Revision,
  ) {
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
    const filter: Filter<AnalysisJob> = {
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
    route: AnalysisRoute,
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
    reason: AnalysisTerminalReason,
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
    job: AnalysisJob,
    workerId: string,
    result: AnalysisResult,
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
    if (completed.matchedCount === 0) {
      await this.results.deleteOne({ _id: result._id });
      return;
    }
    await this.journals.updateOne(
      {
        _id: result.entryId,
        ownerAccountId: result.userId,
        deleted: false,
        currentRevision: result.journalRevision,
      },
      { $set: { analysisState: "current" } },
    );
  }
}
