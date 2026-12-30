import { Module, type DynamicModule, type Provider } from "@nestjs/common";
import { CareConsentClient } from "../analysis/care-consent.client.js";
import type { ConsentClient } from "../analysis/ai-consent.js";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import {
  RoutedLongitudinalProvider,
  type LongitudinalProvider,
} from "../llm-providers/llm-providers.js";
import {
  ConsultationEntitlementClient,
  VersionedLongitudinalModelRouter,
  type EntitlementClient,
  type LongitudinalModelRouter,
} from "../model-routing/model-routing.js";
import {
  CONSENT_CLIENT,
  ENTITLEMENT_CLIENT,
  type LongitudinalAnalysisDependencies,
  type LongitudinalAnalysisRepository,
  MODEL_ROUTER,
  PROVIDER,
  REPOSITORY,
  WORKER,
} from "./longitudinal-analysis.types.js";
import { MongoLongitudinalAnalysisRepository } from "./longitudinal-analysis.repository.js";
import { LongitudinalAnalysisWorker } from "./longitudinal-analysis.worker.js";
import { LongitudinalAnalysisService } from "./longitudinal-analysis.service.js";
import {
  LongitudinalAnalysisConsumerController,
  LongitudinalAnalysisController,
} from "./longitudinal-analysis.controller.js";

export const registerLongitudinalAnalysisModule = (
  configuration: Configuration,
  dependencies: LongitudinalAnalysisDependencies = {},
): DynamicModule => {
  const repositoryProvider: Provider = dependencies.repository
    ? { provide: REPOSITORY, useValue: dependencies.repository }
    : {
        provide: REPOSITORY,
        useFactory: () =>
          new MongoLongitudinalAnalysisRepository(configuration),
      };
  return {
    module: LongitudinalAnalysisModule,
    controllers: [
      LongitudinalAnalysisController,
      LongitudinalAnalysisConsumerController,
    ],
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
            useFactory: () =>
              new VersionedLongitudinalModelRouter(configuration),
          },
      dependencies.provider
        ? { provide: PROVIDER, useValue: dependencies.provider }
        : {
            provide: PROVIDER,
            useFactory: () => new RoutedLongitudinalProvider(configuration),
          },
      {
        provide: WORKER,
        useFactory: (
          repository: LongitudinalAnalysisRepository,
          consent: ConsentClient,
          entitlement: EntitlementClient,
          router: LongitudinalModelRouter,
          provider: LongitudinalProvider,
        ) =>
          new LongitudinalAnalysisWorker(
            repository,
            consent,
            entitlement,
            router,
            provider,
            configuration,
          ),
        inject: [
          REPOSITORY,
          CONSENT_CLIENT,
          ENTITLEMENT_CLIENT,
          MODEL_ROUTER,
          PROVIDER,
        ],
      },
      {
        provide: LongitudinalAnalysisService,
        useFactory: (
          repository: LongitudinalAnalysisRepository,
          consent: ConsentClient,
          worker: LongitudinalAnalysisWorker,
        ) =>
          new LongitudinalAnalysisService(
            repository,
            consent,
            worker,
            configuration,
          ),
        inject: [REPOSITORY, CONSENT_CLIENT, WORKER],
      },
    ],
  };
};

@Module({})
export class LongitudinalAnalysisModule {
  readonly moduleName = "longitudinal-analysis";
}
