import { Module, type DynamicModule, type Provider } from "@nestjs/common";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import {
  RoutedExactRevisionProvider,
  type ExactRevisionProvider,
} from "../llm-providers/llm-providers.js";
import {
  ConsultationEntitlementClient,
  VersionedModelRouter,
  type EntitlementClient,
  type ModelRouter,
} from "../model-routing/model-routing.js";
import type { ConsentClient } from "./ai-consent.js";
import { CareConsentClient } from "./care-consent.client.js";
import {
  ANALYSIS_PROVIDER,
  ANALYSIS_REPOSITORY,
  ANALYSIS_WORKER,
  type AnalysisDependencies,
  type AnalysisRepository,
  CONSENT_CLIENT,
  ENTITLEMENT_CLIENT,
  MODEL_ROUTER,
} from "./analysis.types.js";
import { MongoAnalysisRepository } from "./analysis.repository.js";
import { AnalysisWorker } from "./analysis.worker.js";
import { AnalysisService } from "./analysis.service.js";
import { AnalysisController } from "./analysis.controller.js";

export const registerAnalysisModule = (
  configuration: Configuration,
  dependencies: AnalysisDependencies = {},
): DynamicModule => {
  const repositoryProvider: Provider = dependencies.repository
    ? { provide: ANALYSIS_REPOSITORY, useValue: dependencies.repository }
    : {
        provide: ANALYSIS_REPOSITORY,
        useFactory: () => new MongoAnalysisRepository(configuration),
      };
  return {
    module: AnalysisModule,
    controllers: [AnalysisController],
    providers: [
      repositoryProvider,
      dependencies.consentClient
        ? { provide: CONSENT_CLIENT, useValue: dependencies.consentClient }
        : {
            provide: CONSENT_CLIENT,
            useFactory: () => new CareConsentClient(configuration),
          },
      dependencies.entitlementClient
        ? {
            provide: ENTITLEMENT_CLIENT,
            useValue: dependencies.entitlementClient,
          }
        : {
            provide: ENTITLEMENT_CLIENT,
            useFactory: () => new ConsultationEntitlementClient(configuration),
          },
      dependencies.router
        ? { provide: MODEL_ROUTER, useValue: dependencies.router }
        : {
            provide: MODEL_ROUTER,
            useFactory: () => new VersionedModelRouter(configuration),
          },
      dependencies.provider
        ? { provide: ANALYSIS_PROVIDER, useValue: dependencies.provider }
        : {
            provide: ANALYSIS_PROVIDER,
            useFactory: () => new RoutedExactRevisionProvider(configuration),
          },
      {
        provide: ANALYSIS_WORKER,
        useFactory: (
          repository: AnalysisRepository,
          consent: ConsentClient,
          entitlement: EntitlementClient,
          router: ModelRouter,
          provider: ExactRevisionProvider,
        ) =>
          new AnalysisWorker(
            repository,
            consent,
            entitlement,
            router,
            provider,
            configuration,
          ),
        inject: [
          ANALYSIS_REPOSITORY,
          CONSENT_CLIENT,
          ENTITLEMENT_CLIENT,
          MODEL_ROUTER,
          ANALYSIS_PROVIDER,
        ],
      },
      {
        provide: AnalysisService,
        useFactory: (
          repository: AnalysisRepository,
          consent: ConsentClient,
          worker: AnalysisWorker,
        ) => new AnalysisService(repository, consent, worker, configuration),
        inject: [ANALYSIS_REPOSITORY, CONSENT_CLIENT, ANALYSIS_WORKER],
      },
    ],
  };
};

@Module({})
export class AnalysisModule {
  readonly moduleName = "analysis";
}
