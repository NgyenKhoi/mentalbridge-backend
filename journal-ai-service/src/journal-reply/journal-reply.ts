import {
  BadRequestException,
  Controller,
  ForbiddenException,
  HttpCode,
  Injectable,
  Module,
  NotFoundException,
  Post,
  Req,
  UnauthorizedException,
  type DynamicModule,
  type OnApplicationShutdown,
} from "@nestjs/common";
import { MongoClient, type Collection } from "mongodb";
import { randomUUID } from "node:crypto";
import { z } from "zod";

import {
  assertAiContextProcessingConsent,
  type ConsentClient,
} from "../analysis/ai-consent.js";
import { CareConsentClient } from "../analysis/care-consent.client.js";
import { selectCompanionProviderRoute } from "../companion-chat/companion-chat.provider.js";
import { crisisCue } from "../companion-chat/companion-response-mode.js";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import { JournalEncryption } from "../journals/journal.encryption.js";
import type { Entry, JournalMood } from "../journals/journal.types.js";
import {
  ProviderFailure,
  RoutedJournalReplyProvider,
  type JournalReplyProvider,
} from "../llm-providers/llm-providers.js";
import { normalizedJournalReplyOutputSchema } from "../prompts/journal-reply.js";
import type { AuthenticatedRequest } from "../security/authenticated-principal.js";
import { policyViolationPattern } from "../support-plan-companion/support-plan-companion.js";

const SOURCE = Symbol("JOURNAL_REPLY_SOURCE");
const CONSENT = Symbol("JOURNAL_REPLY_CONSENT");
const PROVIDER = Symbol("JOURNAL_REPLY_PROVIDER");

export const journalReplyRequestSchema = z
  .object({ journalId: z.uuid() })
  .strict();

type FallbackReason =
  | "CONSENT_REQUIRED"
  | "CONSENT_UNAVAILABLE"
  | "NOT_LOW"
  | "SAFETY"
  | "PROVIDER_TIMEOUT"
  | "PROVIDER_QUOTA_LIMITED"
  | "PROVIDER_UNAVAILABLE"
  | "MALFORMED_OUTPUT";

type JournalReplyResponse =
  | { delivery: "GENERATED"; text: string }
  | { delivery: "TEMPLATE"; reason: FallbackReason };

interface JournalReplyRequest extends AuthenticatedRequest {
  readonly id?: string;
  readonly body: unknown;
}

export interface JournalReplySource {
  find(
    ownerAccountId: string,
    journalId: string,
  ): Promise<{ revision: number; mood: JournalMood | null } | null>;
  readText(
    ownerAccountId: string,
    journalId: string,
    revision: number,
  ): Promise<string | null>;
}

export interface JournalReplyDependencies {
  source?: JournalReplySource;
  consentClient?: ConsentClient;
  provider?: JournalReplyProvider;
}

@Injectable()
export class MongoJournalReplySource
  implements JournalReplySource, OnApplicationShutdown
{
  private readonly client: MongoClient;
  private readonly journals: Collection<Entry>;
  private readonly encryption: JournalEncryption;

  constructor(configuration: ServiceConfiguration) {
    this.client = new MongoClient(configuration.MONGODB_URI, {
      connectTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
      serverSelectionTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
    });
    this.journals = this.client
      .db(configuration.MONGODB_DATABASE)
      .collection("journal_entries");
    this.encryption = new JournalEncryption(configuration);
  }

  async find(ownerAccountId: string, journalId: string) {
    const entry = await this.journals.findOne(
      { _id: journalId, ownerAccountId, deleted: false },
      {
        projection: {
          currentRevision: 1,
          "revisions.revision": 1,
          "revisions.mood": 1,
        },
      },
    );
    const revision = entry?.revisions.find(
      (item) => item.revision === entry.currentRevision,
    );
    return revision
      ? {
          revision: revision.revision,
          mood: this.encryption.decryptMood(
            ownerAccountId,
            journalId,
            revision,
          ),
        }
      : null;
  }

  async readText(ownerAccountId: string, journalId: string, revision: number) {
    const entry = await this.journals.findOne(
      {
        _id: journalId,
        ownerAccountId,
        deleted: false,
        currentRevision: revision,
      },
      { projection: { revisions: { $elemMatch: { revision } } } },
    );
    const current = entry?.revisions[0];
    return current
      ? this.encryption.decrypt(ownerAccountId, journalId, current)
      : null;
  }

  async onApplicationShutdown() {
    await this.client.close();
  }
}

const bannedWording =
  /khỏi bệnh|chẩn đoán|chữa|đừng buồn|bệnh|điều trị|trầm cảm|cố lên|mọi chuyện sẽ ổn|bác sĩ/iu;
const markupOrLink =
  /[<>`*_#[\]{}|]|[a-z][a-z\d+.-]*:\/\/|https?:|www\.|mailto:|\b[\p{L}\d-]+\.[\p{L}]{2,}\b/iu;

const validReply = (text: string): boolean => {
  const sentences = text
    .split(/[.!?…]+/u)
    .map((part) => part.trim())
    .filter(Boolean);
  return (
    sentences.length >= 1 &&
    (sentences.length <= 2 ||
      (sentences.length === 3 && (sentences[0]?.length ?? 21) <= 20)) &&
    !bannedWording.test(text) &&
    !policyViolationPattern.test(text) &&
    !markupOrLink.test(text)
  );
};

const fallback = (reason: FallbackReason): JournalReplyResponse => ({
  delivery: "TEMPLATE",
  reason,
});

const fallbackReasonFor = (error: unknown): FallbackReason => {
  if (!(error instanceof ProviderFailure)) return "PROVIDER_UNAVAILABLE";
  if (error.reason === "TIMEOUT") return "PROVIDER_TIMEOUT";
  if (
    error.diagnostics.httpStatus === 429 ||
    (error.diagnostics.quotaIds?.length ?? 0) > 0 ||
    (error.diagnostics.quotaMetrics?.length ?? 0) > 0
  )
    return "PROVIDER_QUOTA_LIMITED";
  return error.reason === "INVALID_RESULT"
    ? "MALFORMED_OUTPUT"
    : "PROVIDER_UNAVAILABLE";
};

@Injectable()
export class JournalReplyService {
  constructor(
    private readonly source: JournalReplySource,
    private readonly consent: ConsentClient,
    private readonly provider: JournalReplyProvider,
    private readonly configuration: ServiceConfiguration,
  ) {}

  private async consentFallback(bearer: string, correlationId: string) {
    try {
      await assertAiContextProcessingConsent(
        this.consent,
        bearer,
        correlationId,
      );
      return null;
    } catch (error) {
      if (error instanceof UnauthorizedException) throw error;
      return fallback(
        error instanceof ForbiddenException
          ? "CONSENT_REQUIRED"
          : "CONSENT_UNAVAILABLE",
      );
    }
  }

  async reply(request: JournalReplyRequest): Promise<JournalReplyResponse> {
    const owner = request.principal?.accountId;
    const authorization = request.headers.authorization;
    if (
      !owner ||
      !z.uuid().safeParse(owner).success ||
      !request.principal?.roles.includes("USER") ||
      typeof authorization !== "string" ||
      !/^Bearer [^\s]+$/.test(authorization)
    )
      throw new UnauthorizedException();
    const parsed = journalReplyRequestSchema.safeParse(request.body);
    if (!parsed.success) throw new BadRequestException();
    const { journalId } = parsed.data;
    const entry = await this.source.find(owner, journalId);
    if (!entry) throw new NotFoundException();
    if (entry.mood !== "LOW" && entry.mood !== "VERY_LOW")
      return fallback("NOT_LOW");

    const bearer = authorization.slice(7);
    const correlationId = request.id ?? randomUUID();
    const denied = await this.consentFallback(bearer, correlationId);
    if (denied) return denied;
    const text = await this.source.readText(owner, journalId, entry.revision);
    if (text === null) throw new NotFoundException();
    if (crisisCue(text)) return fallback("SAFETY");

    let signal: AbortSignal | undefined;
    let onTimeout: (() => void) | undefined;
    try {
      const route = selectCompanionProviderRoute(this.configuration, "FREE");
      const withdrawn = await this.consentFallback(bearer, correlationId);
      if (withdrawn) return withdrawn;
      signal = AbortSignal.timeout(8_000);
      const deadline = new Promise<never>((_resolve, reject) => {
        onTimeout = () => {
          reject(new ProviderFailure("RETRYABLE", "TIMEOUT"));
        };
        signal?.addEventListener("abort", onTimeout, { once: true });
      });
      const analysis = await Promise.race([
        this.provider.reply(text.slice(0, 1_500), route, signal),
        deadline,
      ]);
      const output = normalizedJournalReplyOutputSchema.safeParse(
        analysis.output,
      );
      if (!output.success || !validReply(output.data.text))
        return fallback("MALFORMED_OUTPUT");
      return { delivery: "GENERATED", text: output.data.text };
    } catch (error) {
      if (error instanceof UnauthorizedException) throw error;
      return fallback(
        signal?.aborted ? "PROVIDER_TIMEOUT" : fallbackReasonFor(error),
      );
    } finally {
      if (onTimeout) signal?.removeEventListener("abort", onTimeout);
    }
  }
}

@Controller("api/v1/ai-companion/journal-replies")
export class JournalReplyController {
  constructor(private readonly service: JournalReplyService) {}

  @Post()
  @HttpCode(200)
  reply(@Req() request: JournalReplyRequest) {
    return this.service.reply(request);
  }
}

@Module({})
class JournalReplyModule {
  readonly moduleName = "journal-reply";
}

export const registerJournalReplyModule = (
  configuration: ServiceConfiguration,
  dependencies: JournalReplyDependencies = {},
): DynamicModule => ({
  module: JournalReplyModule,
  controllers: [JournalReplyController],
  providers: [
    {
      provide: SOURCE,
      useFactory: () =>
        dependencies.source ?? new MongoJournalReplySource(configuration),
    },
    {
      provide: CONSENT,
      useValue:
        dependencies.consentClient ?? new CareConsentClient(configuration),
    },
    {
      provide: PROVIDER,
      useValue:
        dependencies.provider ?? new RoutedJournalReplyProvider(configuration),
    },
    {
      provide: JournalReplyService,
      useFactory: (
        source: JournalReplySource,
        consent: ConsentClient,
        provider: JournalReplyProvider,
      ) => new JournalReplyService(source, consent, provider, configuration),
      inject: [SOURCE, CONSENT, PROVIDER],
    },
  ],
});
