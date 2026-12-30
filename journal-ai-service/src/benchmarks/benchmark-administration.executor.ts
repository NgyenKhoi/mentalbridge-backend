import {
  Injectable,
  ServiceUnavailableException,
  UnprocessableEntityException,
} from "@nestjs/common";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import { BenchmarkRunner } from "./benchmark.js";
import type {
  BenchmarkAdministrationExecutor,
  GovernedDataset,
} from "./benchmark-administration.types.js";

@Injectable()
export class ConfiguredBenchmarkAdministrationExecutor implements BenchmarkAdministrationExecutor {
  constructor(private readonly configuration: ServiceConfiguration) {}

  prepare(provider: "GEMINI" | "OPENAI" | "BEDROCK", model: string) {
    if (!this.configuration.BENCHMARK_ENABLED)
      throw new ServiceUnavailableException("Benchmark execution is disabled");
    const gemini =
      provider === "GEMINI" ? this.configuration.BENCHMARK_GEMINI_ROUTE : null;
    const openAi =
      provider === "OPENAI" ? this.configuration.BENCHMARK_OPENAI_ROUTE : null;
    const bedrock =
      provider === "BEDROCK"
        ? this.configuration.BENCHMARK_BEDROCK_ROUTE
        : null;
    const selected = gemini ?? openAi ?? bedrock;
    if (selected?.model !== model)
      throw new UnprocessableEntityException(
        "The requested provider model is not an approved benchmark candidate",
      );
    return { ...selected, provider };
  }

  async run(
    runId: string,
    dataset: GovernedDataset,
    provider: "GEMINI" | "OPENAI" | "BEDROCK",
    model: string,
  ) {
    this.prepare(provider, model);
    const gemini =
      provider === "GEMINI" ? this.configuration.BENCHMARK_GEMINI_ROUTE : null;
    const openAi =
      provider === "OPENAI" ? this.configuration.BENCHMARK_OPENAI_ROUTE : null;
    const bedrock =
      provider === "BEDROCK"
        ? this.configuration.BENCHMARK_BEDROCK_ROUTE
        : null;
    const scopedConfiguration: ServiceConfiguration = {
      ...this.configuration,
      BENCHMARK_GEMINI_ROUTE: gemini,
      BENCHMARK_OPENAI_ROUTE: openAi,
      BENCHMARK_BEDROCK_ROUTE: bedrock,
    };
    return new BenchmarkRunner(
      scopedConfiguration,
      undefined,
      undefined,
      () =>
        Promise.resolve({
          dataset,
          sha256: dataset.sha256,
        }),
      { runId, precreated: true },
    ).run();
  }
}
