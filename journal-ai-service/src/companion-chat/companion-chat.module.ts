import { Module, type DynamicModule } from "@nestjs/common";
import { CareConsentClient } from "../analysis/care-consent.client.js";
import type { ConsentClient } from "../analysis/ai-consent.js";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import {
  ConsultationEntitlementClient,
  type EntitlementClient,
} from "../model-routing/model-routing.js";
import {
  type ChatContextAssembler,
  type ChatProvider,
  type ChatRepository,
  CLOCK,
  type CompanionChatDependencies,
  type CompanionClock,
  CONSENT,
  CONTEXT,
  ENTITLEMENT,
  PROVIDER,
  REPOSITORY,
} from "./companion-chat.types.js";
import { MongoChatRepository } from "./companion-chat.repository.js";
import { OwnerVerifiedContextAssembler } from "./companion-chat.context-assembler.js";
import { RoutedChatProvider } from "./companion-chat.provider.js";
import { CompanionChatService } from "./companion-chat.service.js";
import { CompanionChatController } from "./companion-chat.controller.js";

export const registerCompanionChatModule = (
  configuration: ServiceConfiguration,
  dependencies: CompanionChatDependencies = {},
): DynamicModule => ({
  module: CompanionChatModule,
  controllers: [CompanionChatController],
  providers: [
    dependencies.repository
      ? { provide: REPOSITORY, useValue: dependencies.repository }
      : {
          provide: REPOSITORY,
          useFactory: () => new MongoChatRepository(configuration),
        },
    dependencies.consentClient
      ? { provide: CONSENT, useValue: dependencies.consentClient }
      : {
          provide: CONSENT,
          useFactory: () => new CareConsentClient(configuration),
        },
    dependencies.entitlementClient
      ? { provide: ENTITLEMENT, useValue: dependencies.entitlementClient }
      : {
          provide: ENTITLEMENT,
          useFactory: () => new ConsultationEntitlementClient(configuration),
        },
    dependencies.contextAssembler
      ? { provide: CONTEXT, useValue: dependencies.contextAssembler }
      : {
          provide: CONTEXT,
          useFactory: (consent: ConsentClient) =>
            new OwnerVerifiedContextAssembler(configuration, consent),
          inject: [CONSENT],
        },
    dependencies.provider
      ? { provide: PROVIDER, useValue: dependencies.provider }
      : {
          provide: PROVIDER,
          useFactory: () => new RoutedChatProvider(configuration),
        },
    {
      provide: CLOCK,
      useValue: dependencies.clock ?? { now: () => new Date() },
    },
    {
      provide: CompanionChatService,
      useFactory: (
        repository: ChatRepository,
        consent: ConsentClient,
        entitlement: EntitlementClient,
        context: ChatContextAssembler,
        provider: ChatProvider,
        clock: CompanionClock,
      ) =>
        new CompanionChatService(
          repository,
          consent,
          entitlement,
          context,
          provider,
          clock,
          configuration,
          dependencies.catalog,
        ),
      inject: [REPOSITORY, CONSENT, ENTITLEMENT, CONTEXT, PROVIDER, CLOCK],
    },
  ],
});

@Module({})
export class CompanionChatModule {
  readonly moduleName = "companion-chat";
}
