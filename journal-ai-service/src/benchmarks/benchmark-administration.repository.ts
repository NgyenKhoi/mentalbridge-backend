import { Injectable, type OnModuleDestroy } from "@nestjs/common";
import { MongoClient, type Collection } from "mongodb";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import type {
  BenchmarkAdministrationStore,
  BenchmarkPrivacyApproval,
  CommandDocument,
  GovernedBenchmarkRun,
  GovernedDataset,
} from "./benchmark-administration.types.js";

interface DatasetDocument extends GovernedDataset {
  readonly _id: string;
}

interface PrivacyApprovalDocument extends BenchmarkPrivacyApproval {
  readonly _id: string;
}

@Injectable()
export class MongoBenchmarkAdministrationStore
  implements BenchmarkAdministrationStore, OnModuleDestroy
{
  private readonly client: MongoClient;
  private readonly datasets: Collection<DatasetDocument>;
  private readonly approvals: Collection<PrivacyApprovalDocument>;
  private readonly runs: Collection<GovernedBenchmarkRun>;
  private readonly commands: Collection<CommandDocument>;

  constructor(configuration: ServiceConfiguration) {
    this.client = new MongoClient(configuration.MONGODB_URI, {
      serverSelectionTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
    });
    const database = this.client.db(configuration.MONGODB_DATABASE);
    this.datasets = database.collection("benchmark_datasets");
    this.approvals = database.collection("benchmark_dataset_approvals");
    this.runs = database.collection("benchmark_runs");
    this.commands = database.collection("benchmark_admin_commands");
  }

  async onModuleDestroy(): Promise<void> {
    await this.client.close();
  }

  async findPrivacyApproval(
    approvalId: string,
  ): Promise<BenchmarkPrivacyApproval | null> {
    const document = await this.approvals.findOne({ _id: approvalId });
    if (!document) return null;
    return {
      registry: document.registry,
      approvalId: document.approvalId,
      approvedBy: document.approvedBy,
      approvedAt: document.approvedAt,
      contentSha256: document.contentSha256,
    };
  }

  async listDatasets(): Promise<GovernedDataset[]> {
    return this.datasets
      .find({
        createdBy: { $exists: true },
        "privacyApproval.registry": "MB369_CURATED_REGISTRY",
      })
      .sort({ datasetId: 1, registeredAt: -1 })
      .limit(100)
      .toArray();
  }

  async findDataset(
    datasetId: string,
    datasetVersion: string,
  ): Promise<GovernedDataset | null> {
    return this.datasets.findOne({
      datasetId,
      version: datasetVersion,
      "privacyApproval.registry": "MB369_CURATED_REGISTRY",
    });
  }

  async insertDataset(dataset: GovernedDataset): Promise<void> {
    await this.datasets.insertOne({
      _id: `${dataset.datasetId}:${dataset.version}`,
      ...dataset,
    });
  }

  async archiveDataset(
    datasetId: string,
    datasetVersion: string,
    at: Date,
  ): Promise<GovernedDataset | null> {
    return this.datasets.findOneAndUpdate(
      {
        datasetId,
        version: datasetVersion,
        archivedAt: null,
        activeRunCount: 0,
      },
      { $set: { archivedAt: at } },
      { returnDocument: "after" },
    );
  }

  async claimDatasetForRun(
    datasetId: string,
    datasetVersion: string,
  ): Promise<GovernedDataset | null> {
    return this.datasets.findOneAndUpdate(
      {
        datasetId,
        version: datasetVersion,
        archivedAt: null,
        "privacyApproval.registry": "MB369_CURATED_REGISTRY",
      },
      { $inc: { activeRunCount: 1 } },
      { returnDocument: "after" },
    );
  }

  async releaseDatasetRun(
    datasetId: string,
    datasetVersion: string,
  ): Promise<void> {
    await this.datasets.updateOne(
      { datasetId, version: datasetVersion, activeRunCount: { $gt: 0 } },
      { $inc: { activeRunCount: -1 } },
    );
  }

  async insertRun(run: GovernedBenchmarkRun): Promise<void> {
    await this.runs.insertOne(run);
  }

  async markRunFailed(
    runId: string,
    classification: "EXECUTION_FAILED",
  ): Promise<void> {
    await this.runs.updateOne(
      { _id: runId, status: "RUNNING" },
      {
        $set: {
          status: "FAILED",
          completedAt: new Date(),
          failureClassification: classification,
        },
      },
    );
  }

  async recoverStaleRuns(startedBefore: Date): Promise<void> {
    const claimed = await this.datasets
      .find({ activeRunCount: { $gt: 0 } })
      .project<Pick<DatasetDocument, "_id" | "datasetId" | "version">>({
        datasetId: 1,
        version: 1,
      })
      .toArray();
    for (const { _id, datasetId, version } of claimed)
      await this.client.withSession((session) =>
        session.withTransaction(async () => {
          const { modifiedCount } = await this.runs.updateMany(
            {
              datasetId,
              datasetVersion: version,
              status: "RUNNING",
              startedAt: { $lt: startedBefore },
            },
            {
              $set: {
                status: "FAILED",
                completedAt: new Date(),
                failureClassification: "EXECUTION_FAILED",
              },
            },
            { session },
          );
          if (modifiedCount > 0)
            await this.datasets.updateOne(
              { _id, activeRunCount: { $gte: modifiedCount } },
              { $inc: { activeRunCount: -modifiedCount } },
              { session },
            );
        }),
      );
  }

  async listRuns(): Promise<GovernedBenchmarkRun[]> {
    return this.runs.find().sort({ startedAt: -1 }).limit(100).toArray();
  }

  async findRun(runId: string): Promise<GovernedBenchmarkRun | null> {
    return this.runs.findOne({ _id: runId });
  }

  async reserveCommand(
    command: CommandDocument,
  ): Promise<CommandDocument | null> {
    try {
      await this.commands.insertOne(command);
      return null;
    } catch (error) {
      if (
        typeof error === "object" &&
        error !== null &&
        "code" in error &&
        error.code === 11000
      )
        return this.commands.findOne({ _id: command._id });
      throw error;
    }
  }

  async completeCommand(commandId: string, response: unknown): Promise<void> {
    await this.commands.updateOne(
      { _id: commandId, state: "PENDING" },
      { $set: { state: "COMPLETED", response } },
    );
  }

  async failCommand(commandId: string): Promise<void> {
    await this.commands.updateOne(
      { _id: commandId, state: "PENDING" },
      { $set: { state: "FAILED" } },
    );
  }
}
