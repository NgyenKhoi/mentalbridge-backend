import {
  Module,
  type DynamicModule,
  type MiddlewareConsumer,
  type NestModule,
  type Provider,
} from "@nestjs/common";
import { APP_GUARD } from "@nestjs/core";

import type { ServiceConfiguration } from "./configuration/configuration.js";
import { HealthController } from "./health/health.controller.js";
import {
  MongoReadinessProbe,
  type ReadinessProbe,
} from "./health/readiness.js";
import { createLogger } from "./observability/logger.js";
import { createMetrics } from "./observability/metrics.js";
import { MetricsController } from "./observability/metrics.controller.js";
import { RequestLoggingMiddleware } from "./observability/request-logging.middleware.js";
import {
  CONFIGURATION_TOKEN,
  LOGGER_TOKEN,
  METRICS_TOKEN,
  READINESS_PROBE_TOKEN,
} from "./observability/tokens.js";
import { IdentityJwtVerifier } from "./security/identity-jwt-verifier.js";
import { JwtAuthenticationGuard } from "./security/jwt-authentication.guard.js";
import { registerJournalModule } from "./journals/journal.module.js";
import { registerAnalysisModule } from "./analysis/analysis.module.js";
import type { AnalysisDependencies } from "./analysis/analysis.types.js";
import { registerEmotionCheckInModule } from "./emotion-check-ins/emotion-check-in.module.js";
import type { EmotionCheckInDependencies } from "./emotion-check-ins/emotion-check-in.types.js";
import {
  registerCompanionStateModule,
  type CompanionStateDependencies,
} from "./companion-state/companion-state.js";
import { registerLongitudinalAnalysisModule } from "./longitudinal-analysis/longitudinal-analysis.module.js";
import type { LongitudinalAnalysisDependencies } from "./longitudinal-analysis/longitudinal-analysis.types.js";
import { registerCompanionChatModule } from "./companion-chat/companion-chat.module.js";
import type { CompanionChatDependencies } from "./companion-chat/companion-chat.types.js";
import {
  registerCompanionVoiceModule,
  type CompanionVoiceDependencies,
} from "./companion-voice/companion-voice.module.js";
import {
  registerSupportGuidePhrasingModule,
  type SupportGuidePhrasingDependencies,
} from "./support-guide-phrasing/support-guide-phrasing.js";
import {
  registerSupportPlanCompanionModule,
  type SupportPlanCompanionDependencies,
} from "./support-plan-companion/support-plan-companion.js";
import {
  registerJournalReplyModule,
  type JournalReplyDependencies,
} from "./journal-reply/journal-reply.js";
import {
  registerNotificationActivityModule,
  type NotificationActivityDependencies,
} from "./notification-activity/notification-activity.js";
import {
  registerConsultationBriefDraftModule,
  type ConsultationBriefDraftDependencies,
} from "./consultation-brief-draft/consultation-brief-draft.js";
import { registerBenchmarkAdministrationModule } from "./benchmarks/benchmark-administration.module.js";
import type { BenchmarkAdministrationDependencies } from "./benchmarks/benchmark-administration.types.js";

export interface ApplicationDependencies {
  readonly readinessProbe?: ReadinessProbe;
  readonly analysis?: AnalysisDependencies;
  readonly emotionCheckIns?: EmotionCheckInDependencies;
  readonly companionState?: CompanionStateDependencies;
  readonly longitudinalAnalysis?: LongitudinalAnalysisDependencies;
  readonly companionChat?: CompanionChatDependencies;
  readonly companionVoice?: CompanionVoiceDependencies;
  readonly supportGuidePhrasing?: SupportGuidePhrasingDependencies;
  readonly supportPlanCompanion?: SupportPlanCompanionDependencies;
  readonly journalReply?: JournalReplyDependencies;
  readonly notificationActivity?: NotificationActivityDependencies;
  readonly consultationBriefDraft?: ConsultationBriefDraftDependencies;
  readonly benchmarkAdministration?: BenchmarkAdministrationDependencies;
}

@Module({})
export class AppModule implements NestModule {
  static register(
    configuration: ServiceConfiguration,
    dependencies: ApplicationDependencies = {},
  ): DynamicModule {
    const readinessProvider: Provider = dependencies.readinessProbe
      ? {
          provide: READINESS_PROBE_TOKEN,
          useValue: dependencies.readinessProbe,
        }
      : {
          provide: READINESS_PROBE_TOKEN,
          useClass: MongoReadinessProbe,
        };

    return {
      module: AppModule,
      imports: [
        registerJournalModule(configuration),
        registerAnalysisModule(configuration, dependencies.analysis),
        registerEmotionCheckInModule(
          configuration,
          dependencies.emotionCheckIns,
        ),
        registerCompanionStateModule(
          configuration,
          dependencies.companionState,
        ),
        registerLongitudinalAnalysisModule(
          configuration,
          dependencies.longitudinalAnalysis,
        ),
        registerCompanionChatModule(configuration, dependencies.companionChat),
        registerCompanionVoiceModule(
          configuration,
          dependencies.companionVoice,
        ),
        registerSupportGuidePhrasingModule(
          configuration,
          dependencies.supportGuidePhrasing,
        ),
        registerSupportPlanCompanionModule(
          configuration,
          dependencies.supportPlanCompanion,
        ),
        registerJournalReplyModule(configuration, dependencies.journalReply),
        registerNotificationActivityModule(
          configuration,
          dependencies.notificationActivity,
        ),
        registerConsultationBriefDraftModule(
          configuration,
          dependencies.consultationBriefDraft,
        ),
        registerBenchmarkAdministrationModule(
          configuration,
          dependencies.benchmarkAdministration,
        ),
      ],
      controllers: [HealthController, MetricsController],
      providers: [
        RequestLoggingMiddleware,
        {
          provide: CONFIGURATION_TOKEN,
          useValue: configuration,
        },
        {
          provide: LOGGER_TOKEN,
          useValue: createLogger(configuration),
        },
        {
          provide: METRICS_TOKEN,
          useValue: createMetrics(configuration),
        },
        readinessProvider,
        IdentityJwtVerifier,
        {
          provide: APP_GUARD,
          useClass: JwtAuthenticationGuard,
        },
      ],
    };
  }

  configure(consumer: MiddlewareConsumer): void {
    consumer.apply(RequestLoggingMiddleware).forRoutes("*");
  }
}
