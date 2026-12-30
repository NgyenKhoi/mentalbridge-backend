import { Injectable, type OnApplicationShutdown } from "@nestjs/common";
import { MongoClient, type Collection } from "mongodb";
import { createDecipheriv } from "node:crypto";
import { z } from "zod";
import {
  assertAiContextProcessingConsent,
  type ConsentClient,
} from "../analysis/ai-consent.js";
import type { ServiceConfiguration } from "../configuration/configuration.js";
import type { Entry, Revision } from "../journals/journal.types.js";
import {
  type ChatContextAssembler,
  ChatProblem,
  type ContextSelection,
  type MinimizedContext,
} from "./companion-chat.types.js";
import { uuid } from "./companion-chat.dto.js";
import { buffer } from "./companion-chat.crypto.js";

const supportPlanSchema = z.looseObject({
  supportPlanId: uuid,
  modelVersion: z.literal(3),
  representationMode: z.enum(["NATIVE_V3", "V2_RESOURCE_ADAPTER"]),
  status: z.enum(["ACTIVE", "PAUSED"]),
  version: z.number().int().min(0),
  focuses: z
    .array(
      z.looseObject({
        title: z.string().trim().min(1).max(255),
        rationale: z.string().trim().min(1).max(2_048).nullable(),
        ordinal: z.number().int().min(1).max(20),
        actions: z
          .array(
            z.looseObject({
              actionType: z.enum([
                "RESOURCE",
                "JOURNAL",
                "EMOTION_CHECK_IN",
                "ROUTINE_SELF_MANAGEMENT",
                "PROFESSIONAL_SUPPORT",
                "REASSESSMENT_SCREENING",
                "SELF_REPORT_REVIEW",
              ]),
              status: z.enum(["DRAFT", "ACTIVE", "ENDED"]),
              ordinal: z.number().int().min(1).max(20),
              presentation: z.looseObject({
                title: z.string().trim().min(1).max(255),
                summary: z.string().trim().min(1).max(4_096).nullable(),
              }),
            }),
          )
          .min(1)
          .max(20),
      }),
    )
    .min(1)
    .max(20),
});

const assessmentHistorySchema = z.looseObject({
  items: z
    .array(
      z.looseObject({
        assessmentId: uuid,
        instrument: z.enum(["PHQ9", "GAD7"]),
        submittedAt: z.string(),
        result: z.looseObject({
          totalScore: z.number().int().min(0).max(27),
          screeningLevel: z.string().min(1).max(32),
          disclaimerCode: z.string().min(1).max(64),
        }),
      }),
    )
    .max(50),
});

const resourceProgressSchema = z.looseObject({
  items: z.array(z.looseObject({ resourceId: uuid })).max(500),
});

const resourceDetailSchema = z.looseObject({
  id: uuid,
  title: z.string().min(1).max(255),
  summary: z.string().max(4_096),
  contentBody: z.string().max(20_000).nullable().optional(),
});

const dateOnly = (value: Date) => value.toISOString().slice(0, 10);

const readContextJson = async (
  response: Response,
  invalidTitle: string,
): Promise<unknown> => {
  try {
    return await response.json();
  } catch {
    throw new ChatProblem(503, "CHAT_CONTEXT_UNAVAILABLE", invalidTitle);
  }
};

@Injectable()
export class OwnerVerifiedContextAssembler
  implements ChatContextAssembler, OnApplicationShutdown
{
  private readonly client: MongoClient;
  private readonly journals: Collection<Entry>;

  constructor(
    private readonly configuration: ServiceConfiguration,
    private readonly consent: ConsentClient,
  ) {
    this.client = new MongoClient(configuration.MONGODB_URI, {
      connectTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
      serverSelectionTimeoutMS: configuration.MONGODB_CONNECTION_TIMEOUT_MS,
    });
    const db = this.client.db(configuration.MONGODB_DATABASE);
    this.journals = db.collection("journal_entries");
  }

  async onApplicationShutdown() {
    await this.client.close();
  }

  async assemble(
    ownerAccountId: string,
    authorization: string,
    correlationId: string,
    selection: ContextSelection,
  ): Promise<MinimizedContext> {
    const sections: string[] = [];
    const kinds = new Set<MinimizedContext["kinds"][number]>();

    if (selection.diary) {
      await assertAiContextProcessingConsent(
        this.consent,
        authorization,
        correlationId,
      );
      await this.client.connect();
      await assertAiContextProcessingConsent(
        this.consent,
        authorization,
        correlationId,
      );
      const rows = await this.journals
        .find({
          ownerAccountId,
          deleted: false,
        })
        .sort({ occurredAt: -1, createdAt: -1, _id: -1 })
        .limit(3)
        .toArray();
      await assertAiContextProcessingConsent(
        this.consent,
        authorization,
        correlationId,
      );
      for (const row of rows) {
        const revision = row.revisions.find(
          (candidate: Revision) => candidate.revision === row.currentRevision,
        );
        if (!revision)
          throw new ChatProblem(
            404,
            "CHAT_CONTEXT_NOT_FOUND",
            "Selected context was not found",
          );
        const decipher = createDecipheriv(
          "aes-256-gcm",
          this.configuration.JOURNAL_ENCRYPTION_KEY,
          buffer(revision.content.iv),
        );
        decipher.setAAD(
          Buffer.from(
            `${ownerAccountId}:${row._id}:${String(row.currentRevision)}`,
          ),
        );
        decipher.setAuthTag(buffer(revision.content.tag));
        const text = Buffer.concat([
          decipher.update(buffer(revision.content.ciphertext)),
          decipher.final(),
        ]).toString("utf8");
        sections.push(`Journal reflection: ${text.slice(0, 1_500)}`);
      }
      if (rows.length > 0) kinds.add("JOURNAL");
    }

    if (selection.screening) {
      await assertAiContextProcessingConsent(
        this.consent,
        authorization,
        correlationId,
      );
      let response: Response;
      try {
        response = await fetch(
          new URL(
            "/api/v1/assessments?limit=3",
            this.configuration.CARE_BASE_URL,
          ),
          {
            headers: {
              authorization: `Bearer ${authorization}`,
              "x-correlation-id": correlationId,
            },
            signal: AbortSignal.timeout(this.configuration.CARE_TIMEOUT_MS),
          },
        );
      } catch {
        throw new ChatProblem(
          503,
          "CHAT_CONTEXT_UNAVAILABLE",
          "Care context is unavailable",
        );
      }
      if (!response.ok)
        throw new ChatProblem(
          503,
          "CHAT_CONTEXT_UNAVAILABLE",
          "Care context is unavailable",
        );
      const parsed = assessmentHistorySchema.safeParse(
        await readContextJson(response, "Care context is invalid"),
      );
      if (!parsed.success)
        throw new ChatProblem(
          503,
          "CHAT_CONTEXT_UNAVAILABLE",
          "Care context is invalid",
        );
      await assertAiContextProcessingConsent(
        this.consent,
        authorization,
        correlationId,
      );
      if (parsed.data.items.length > 0) {
        sections.push(
          `Recent screening summaries (not diagnoses): ${JSON.stringify(
            parsed.data.items.slice(0, 3).map((item) => ({
              instrument: item.instrument,
              submittedAt: item.submittedAt,
              totalScore: item.result.totalScore,
              screeningLevel: item.result.screeningLevel,
              disclaimerCode: item.result.disclaimerCode,
            })),
          )}`,
        );
        kinds.add("REASSESSMENT");
      }
    }

    if (selection.plan) {
      await assertAiContextProcessingConsent(
        this.consent,
        authorization,
        correlationId,
      );
      let response: Response;
      try {
        response = await fetch(
          new URL(
            "/api/v2/support-plans/current",
            this.configuration.CARE_BASE_URL,
          ),
          {
            headers: {
              authorization: `Bearer ${authorization}`,
              "x-correlation-id": correlationId,
            },
            signal: AbortSignal.timeout(this.configuration.CARE_TIMEOUT_MS),
          },
        );
      } catch {
        throw new ChatProblem(
          503,
          "CHAT_CONTEXT_UNAVAILABLE",
          "Care context is unavailable",
        );
      }
      if (response.status !== 404) {
        if (!response.ok)
          throw new ChatProblem(
            503,
            "CHAT_CONTEXT_UNAVAILABLE",
            "Care context is unavailable",
          );
        const parsed = supportPlanSchema.safeParse(
          await readContextJson(response, "Care context is invalid"),
        );
        if (!parsed.success)
          throw new ChatProblem(
            503,
            "CHAT_CONTEXT_UNAVAILABLE",
            "Care context is invalid",
          );
        await assertAiContextProcessingConsent(
          this.consent,
          authorization,
          correlationId,
        );
        let remaining = 5;
        const focuses = parsed.data.focuses
          .toSorted((left, right) => left.ordinal - right.ordinal)
          .flatMap((focus) => {
            if (remaining === 0) return [];
            const actions = focus.actions
              .toSorted((left, right) => left.ordinal - right.ordinal)
              .filter((action) => action.status === "ACTIVE")
              .slice(0, remaining)
              .map((action) => ({
                type: action.actionType,
                title: action.presentation.title,
                summary: action.presentation.summary,
              }));
            remaining -= actions.length;
            return actions.length === 0
              ? []
              : [
                  {
                    title: focus.title,
                    rationale: focus.rationale,
                    actions,
                  },
                ];
          });
        sections.push(
          `Current SupportPlan: ${JSON.stringify({
            status: parsed.data.status,
            version: parsed.data.version,
            focuses,
          })}`,
        );
        kinds.add("SUPPORT_PLAN");
      }
    }

    if (selection.resourceIds.length > 0) {
      await assertAiContextProcessingConsent(
        this.consent,
        authorization,
        correlationId,
      );
      const now = new Date();
      const from = new Date(now.getTime() - 31 * 86_400_000);
      const progressUrl = new URL(
        "/api/v1/resource-progress",
        this.configuration.CONTENT_BASE_URL,
      );
      progressUrl.searchParams.set("from", dateOnly(from));
      progressUrl.searchParams.set("to", dateOnly(now));
      let progressResponse: Response;
      try {
        progressResponse = await fetch(progressUrl, {
          headers: {
            authorization: `Bearer ${authorization}`,
            "x-correlation-id": correlationId,
          },
          signal: AbortSignal.timeout(this.configuration.CONTENT_TIMEOUT_MS),
        });
      } catch {
        throw new ChatProblem(
          503,
          "CHAT_CONTEXT_UNAVAILABLE",
          "Resource context is unavailable",
        );
      }
      if (!progressResponse.ok)
        throw new ChatProblem(
          503,
          "CHAT_CONTEXT_UNAVAILABLE",
          "Resource context is unavailable",
        );
      const progress = resourceProgressSchema.safeParse(
        await readContextJson(progressResponse, "Resource context is invalid"),
      );
      if (!progress.success)
        throw new ChatProblem(
          503,
          "CHAT_CONTEXT_UNAVAILABLE",
          "Resource context is invalid",
        );
      const owned = new Set(progress.data.items.map((item) => item.resourceId));
      if (selection.resourceIds.some((resourceId) => !owned.has(resourceId)))
        throw new ChatProblem(
          404,
          "CHAT_CONTEXT_NOT_FOUND",
          "Selected resource context was not found",
        );
      const resources = await Promise.all(
        selection.resourceIds.map(async (resourceId) => {
          await assertAiContextProcessingConsent(
            this.consent,
            authorization,
            correlationId,
          );
          let response: Response;
          try {
            response = await fetch(
              new URL(
                `/api/v1/resources/${encodeURIComponent(resourceId)}?locale=vi-VN`,
                this.configuration.CONTENT_BASE_URL,
              ),
              {
                headers: { "x-correlation-id": correlationId },
                signal: AbortSignal.timeout(
                  this.configuration.CONTENT_TIMEOUT_MS,
                ),
              },
            );
          } catch {
            throw new ChatProblem(
              503,
              "CHAT_CONTEXT_UNAVAILABLE",
              "Resource context is unavailable",
            );
          }
          if (response.status === 404)
            throw new ChatProblem(
              404,
              "CHAT_CONTEXT_NOT_FOUND",
              "Selected resource context was not found",
            );
          if (!response.ok)
            throw new ChatProblem(
              503,
              "CHAT_CONTEXT_UNAVAILABLE",
              "Resource context is unavailable",
            );
          const parsed = resourceDetailSchema.safeParse(
            await readContextJson(response, "Resource context is invalid"),
          );
          if (!parsed.success)
            throw new ChatProblem(
              503,
              "CHAT_CONTEXT_UNAVAILABLE",
              "Resource context is invalid",
            );
          return parsed.data;
        }),
      );
      await assertAiContextProcessingConsent(
        this.consent,
        authorization,
        correlationId,
      );
      sections.push(
        `Resources the user viewed: ${JSON.stringify(
          resources.map((resource) => ({
            title: resource.title,
            summary: resource.summary,
            content: resource.contentBody?.slice(0, 1_200) ?? null,
          })),
        )}`,
      );
      kinds.add("RESOURCE");
    }

    return { kinds: [...kinds], prompt: sections.join("\n").slice(0, 8_000) };
  }
}
