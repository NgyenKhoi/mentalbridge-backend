import { Module, type DynamicModule, type Provider } from "@nestjs/common";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import { CareConsentClient } from "../analysis/care-consent.client.js";
import {
  CLOCK,
  CONSENT,
  CRYPTO,
  type EmotionCheckInDependencies,
  REPOSITORY,
} from "./emotion-check-in.types.js";
import { EmotionCheckInCrypto } from "./emotion-check-in.crypto.js";
import { MongoEmotionCheckInRepository } from "./emotion-check-in.repository.js";
import { EmotionCheckInService } from "./emotion-check-in.service.js";
import {
  EmotionCheckInContextController,
  EmotionCheckInController,
  EmotionCheckInProgressController,
} from "./emotion-check-in.controller.js";

export const registerEmotionCheckInModule = (
  configuration: Configuration,
  dependencies: EmotionCheckInDependencies = {},
): DynamicModule => {
  const repository: Provider = dependencies.repository
    ? { provide: REPOSITORY, useValue: dependencies.repository }
    : {
        provide: REPOSITORY,
        useFactory: () => new MongoEmotionCheckInRepository(configuration),
      };
  const consent: Provider = dependencies.consentClient
    ? { provide: CONSENT, useValue: dependencies.consentClient }
    : {
        provide: CONSENT,
        useFactory: () => new CareConsentClient(configuration),
      };
  return {
    module: EmotionCheckInModule,
    controllers: [
      EmotionCheckInController,
      EmotionCheckInContextController,
      EmotionCheckInProgressController,
    ],
    providers: [
      EmotionCheckInService,
      repository,
      consent,
      {
        provide: CRYPTO,
        useFactory: () => new EmotionCheckInCrypto(configuration),
      },
      {
        provide: CLOCK,
        useValue: dependencies.clock ?? { now: () => new Date() },
      },
    ],
  };
};

@Module({})
// Nest uses this class as declarative module metadata.
// eslint-disable-next-line @typescript-eslint/no-extraneous-class
export class EmotionCheckInModule {}
