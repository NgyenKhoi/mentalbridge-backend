import { Module, type DynamicModule, type Provider } from "@nestjs/common";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import {
  type BenchmarkAdministrationDependencies,
  type BenchmarkAdministrationExecutor,
  type BenchmarkAdministrationStore,
  EXECUTOR,
  STORE,
} from "./benchmark-administration.types.js";
import { MongoBenchmarkAdministrationStore } from "./benchmark-administration.repository.js";
import { ConfiguredBenchmarkAdministrationExecutor } from "./benchmark-administration.executor.js";
import { BenchmarkAdministrationService } from "./benchmark-administration.service.js";
import { BenchmarkAdministrationController } from "./benchmark-administration.controller.js";

export const registerBenchmarkAdministrationModule = (
  configuration: ServiceConfiguration,
  dependencies: BenchmarkAdministrationDependencies = {},
): DynamicModule => {
  const providers: Provider[] = [
    {
      provide: STORE,
      useValue:
        dependencies.store ??
        new MongoBenchmarkAdministrationStore(configuration),
    },
    {
      provide: EXECUTOR,
      useValue:
        dependencies.executor ??
        new ConfiguredBenchmarkAdministrationExecutor(configuration),
    },
    {
      provide: BenchmarkAdministrationService,
      useFactory: (
        store: BenchmarkAdministrationStore,
        executor: BenchmarkAdministrationExecutor,
      ) => new BenchmarkAdministrationService(store, executor, configuration),
      inject: [STORE, EXECUTOR],
    },
  ];
  return {
    module: BenchmarkAdministrationModule,
    controllers: [BenchmarkAdministrationController],
    providers,
  };
};

@Module({})
// eslint-disable-next-line @typescript-eslint/no-extraneous-class
export class BenchmarkAdministrationModule {}
