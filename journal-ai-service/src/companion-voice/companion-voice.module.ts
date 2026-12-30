import {
  Module,
  type DynamicModule,
  type OnApplicationShutdown,
  type OnModuleInit,
} from "@nestjs/common";
import { MongoClient } from "mongodb";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import { createLogger } from "../observability/logger.js";
import { CONFIGURATION_TOKEN, LOGGER_TOKEN } from "../observability/tokens.js";
import { IdentityJwtVerifier } from "../security/identity-jwt-verifier.js";
import {
  CurrentVoiceOwnerAuthorizer,
  type VoiceOwnerAuthorizer,
} from "./voice-authorization.js";
import { VoiceAccessService, type VoiceAccessLedger } from "./voice-access.js";
import { MongoVoiceLedger, type VoicePlan } from "./voice-ledger.js";
import {
  LiveKitVoiceMedia,
  VoiceMediaError,
  type VoiceMediaProvider,
} from "./voice-media-provider.js";
import { MongoVoiceMediaStore } from "./voice-media-store.js";
import { VoiceSessionsService } from "./voice-sessions.js";
import { ChatCrypto } from "../companion-chat/companion-chat.crypto.js";
import type {
  ChatProvider,
  Conversation,
} from "../companion-chat/companion-chat.types.js";
import { VoiceContextHandoffs } from "./voice-context-handoff.js";
import { createVoiceProvider } from "./voice-provider.js";
import { VoiceTurnService, type VoiceTurnMetric } from "./voice-turn.js";
import type { VoiceAuthorizationDiagnostic } from "./voice-authorization-profile.js";
import { MongoVoiceTurnStore } from "./voice-turn-store.js";
import {
  VOICE_SESSIONS,
  VOICE_TURNS,
  VoiceUserController,
  VoiceWorkerController,
  VoiceUserGuard,
  VoiceWorkerGuard,
  type VoiceSessionOperations,
} from "./voice-session-boundary.js";

class VoiceMaintenance implements OnModuleInit, OnApplicationShutdown {
  private timer: ReturnType<typeof setInterval> | undefined;
  private inFlight: Promise<void> | undefined;

  constructor(
    private readonly access: Pick<VoiceSessionsService, "reconcile">,
    private readonly enabled: boolean,
    private readonly unavailable: () => void,
    private readonly close: () => Promise<void>,
  ) {}

  onModuleInit(): void {
    if (!this.enabled) return;
    this.timer = setInterval(() => {
      if (this.inFlight) return;
      this.inFlight = this.access
        .reconcile()
        .catch(this.unavailable)
        .finally(() => {
          this.inFlight = undefined;
        });
    }, 1_000);
    this.timer.unref();
  }

  async onApplicationShutdown(): Promise<void> {
    if (this.timer) clearInterval(this.timer);
    await this.inFlight;
    await this.close();
  }
}

export interface CompanionVoiceDependencies {
  readonly ledger?: VoiceAccessLedger;
  readonly media?: VoiceMediaProvider;
  readonly sessions?: VoiceSessionOperations;
  readonly turns?: Pick<VoiceTurnService, "generate">;
  readonly turnProvider?: ChatProvider;
  readonly turnTelemetry?: (metric: VoiceTurnMetric) => void;
  readonly authorizationTelemetry?: (
    metric: VoiceAuthorizationDiagnostic,
  ) => void;
  readonly authorizer?: VoiceOwnerAuthorizer;
  readonly clock?: () => Date;
  readonly providerReady?: (plan: VoicePlan) => boolean;
  readonly telemetry?: (outcome: string) => void;
  readonly maintenance?: boolean;
}

@Module({})
class CompanionVoiceModule {
  readonly moduleName = "companion-voice";
}

export const registerCompanionVoiceModule = (
  configuration: ServiceConfiguration,
  dependencies: CompanionVoiceDependencies = {},
): DynamicModule => {
  const client = new MongoClient(configuration.MONGODB_URI, {
    serverSelectionTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
  });
  const coreLedger = new MongoVoiceLedger(
    client,
    configuration.MONGODB_DATABASE,
    configuration.VOICE_PILOT,
  );
  const ledger = dependencies.ledger ?? coreLedger;
  const conversations = client
    .db(configuration.MONGODB_DATABASE)
    .collection<Conversation>("ai_companion_conversations");
  const handoffs = new VoiceContextHandoffs(
    configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
    {
      findConversation: (ownerAccountId, _id) =>
        conversations.findOne({ _id, ownerAccountId }),
      appendVoiceMessages: (
        ownerAccountId,
        _id,
        voiceSessionId,
        messages,
        updatedAt,
      ) =>
        conversations.updateOne(
          {
            _id,
            ownerAccountId,
            expiresAt: { $gt: updatedAt },
            "messages.voiceSessionId": { $ne: voiceSessionId },
            $expr: { $lte: [{ $size: "$messages" }, 400 - messages.length] },
          },
          { $push: { messages: { $each: messages } }, $set: { updatedAt } },
        ),
    },
    new ChatCrypto(configuration),
    dependencies.clock,
  );
  const logger = createLogger(configuration);
  const telemetry =
    dependencies.telemetry ??
    ((outcome: string, stage?: string) => {
      logger.info({
        event: "voice_access",
        outcome,
        ...(stage ? { stage } : {}),
      });
    });
  const service = new VoiceAccessService(
    ledger,
    dependencies.authorizer ??
      new CurrentVoiceOwnerAuthorizer(
        {
          careBaseUrl: configuration.CARE_BASE_URL,
          consultationBaseUrl: configuration.CONSULTATION_BASE_URL,
          careToken: configuration.VOICE_OWNER_TOKENS?.care ?? null,
          entitlementToken:
            configuration.VOICE_OWNER_TOKENS?.entitlement ?? null,
        },
        undefined,
        undefined,
        (diagnostic) => {
          logger.info({ event: "voice_owner_authorization", ...diagnostic });
        },
      ),
    configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
    dependencies.providerReady ??
      (() =>
        Boolean(
          configuration.VOICE_MEDIA?.enabled &&
          configuration.VOICE_MEDIA.approvedVersion &&
          configuration.VOICE_MEDIA.serverUrl &&
          configuration.VOICE_MEDIA.apiKey &&
          configuration.VOICE_MEDIA.apiSecret &&
          configuration.VOICE_MEDIA.workerToken &&
          configuration.VOICE_OWNER_TOKENS?.care &&
          configuration.VOICE_OWNER_TOKENS.entitlement,
        )),
    dependencies.clock,
    telemetry,
    configuration.VOICE_PILOT,
  );
  const disabled = () => Promise.reject(new VoiceMediaError());
  const mediaConfiguration = configuration.VOICE_MEDIA;
  const media =
    dependencies.media ??
    (mediaConfiguration?.serverUrl &&
    mediaConfiguration.apiKey &&
    mediaConfiguration.apiSecret
      ? new LiveKitVoiceMedia(mediaConfiguration, undefined, (diagnostic) => {
          logger.info({ event: "voice_media_inspection", ...diagnostic });
        })
      : {
          createRoom: disabled,
          dispatch: disabled,
          inspect: disabled,
          connection: disabled,
          stop: disabled,
        });
  const sessions = new VoiceSessionsService(
    coreLedger,
    service,
    new MongoVoiceMediaStore(client, configuration.MONGODB_DATABASE),
    media,
    configuration.JOURNAL_IDEMPOTENCY_HMAC_KEY,
    dependencies.clock,
    telemetry,
    handoffs,
    coreLedger.measurements,
    dependencies.authorizationTelemetry ??
      ((metric) => {
        logger.info({ event: "voice_authorization_profile", ...metric });
      }),
  );
  const turns = new VoiceTurnService(
    sessions,
    new MongoVoiceTurnStore(client, configuration.MONGODB_DATABASE),
    dependencies.turnProvider ?? createVoiceProvider(configuration),
    configuration,
    dependencies.clock,
    dependencies.turnTelemetry ??
      ((metric) => {
        logger.info({ event: "voice_turn", ...metric });
      }),
    handoffs,
  );
  return {
    module: CompanionVoiceModule,
    controllers: [VoiceUserController, VoiceWorkerController],
    providers: [
      { provide: CONFIGURATION_TOKEN, useValue: configuration },
      { provide: LOGGER_TOKEN, useValue: logger },
      IdentityJwtVerifier,
      VoiceUserGuard,
      VoiceWorkerGuard,
      { provide: VOICE_SESSIONS, useValue: dependencies.sessions ?? sessions },
      { provide: VOICE_TURNS, useValue: dependencies.turns ?? turns },
      { provide: VoiceTurnService, useValue: turns },
      { provide: VoiceSessionsService, useValue: sessions },
      { provide: VoiceAccessService, useValue: service },
      { provide: VoiceContextHandoffs, useValue: handoffs },
      {
        provide: VoiceMaintenance,
        useValue: new VoiceMaintenance(
          {
            reconcile: async () => {
              await sessions.reconcile();
              await turns.reconcile();
            },
          },
          dependencies.maintenance ??
            configuration.VOICE_OWNER_TOKENS !== undefined,
          () => {
            telemetry("RECONCILIATION_UNAVAILABLE");
          },
          () => {
            turns.close();
            handoffs.close();
            return client.close();
          },
        ),
      },
    ],
    exports: [VoiceAccessService, VoiceSessionsService, VoiceTurnService],
  };
};
