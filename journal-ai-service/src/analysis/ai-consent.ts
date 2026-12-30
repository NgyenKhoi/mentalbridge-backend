import {
  ForbiddenException,
  ServiceUnavailableException,
  UnauthorizedException,
} from "@nestjs/common";
import { z } from "zod";

const consentLevelSchema = (
  consentType: "AI_PROCESSING" | "AI_CONTEXT_PROCESSING",
  currentVersion: string,
  context: boolean,
) =>
  z
    .object({
      authorized: z.boolean(),
      reason: z.enum([
        "GRANTED",
        "MISSING",
        "REVOKED",
        "POLICY_OUTDATED",
        "DEPENDENCY_REQUIRED",
      ]),
      consentType: z.literal(consentType),
      policyVersion: z.string().min(1).max(64).nullable(),
      decidedAt: z.iso.datetime({ offset: true }).nullable(),
    })
    .strict()
    .superRefine((decision, validation) => {
      if (
        decision.authorized !== (decision.reason === "GRANTED") ||
        (!context && decision.reason === "DEPENDENCY_REQUIRED") ||
        (decision.reason === "MISSING"
          ? decision.policyVersion !== null || decision.decidedAt !== null
          : decision.policyVersion === null || decision.decidedAt === null) ||
        ((decision.reason === "GRANTED" ||
          decision.reason === "DEPENDENCY_REQUIRED") &&
          decision.policyVersion !== currentVersion) ||
        (decision.reason === "POLICY_OUTDATED" &&
          decision.policyVersion === currentVersion)
      )
        validation.addIssue({
          code: "custom",
          message: "Inconsistent consent authorization",
        });
    });

const consentSchema = z
  .object({
    chat: consentLevelSchema(
      "AI_PROCESSING",
      "ai-processing-capstone-v2",
      false,
    ),
    context: consentLevelSchema(
      "AI_CONTEXT_PROCESSING",
      "ai-context-processing-capstone-v1",
      true,
    ),
    checkedAt: z.iso.datetime({ offset: true }),
  })
  .strict()
  .superRefine((snapshot, validation) => {
    if (
      (snapshot.context.authorized && !snapshot.chat.authorized) ||
      (snapshot.context.reason === "DEPENDENCY_REQUIRED" &&
        snapshot.chat.authorized)
    )
      validation.addIssue({
        code: "custom",
        message: "Inconsistent consent dependency",
      });
  });

export interface ConsentDecision {
  authorized: boolean;
  reason:
    | "GRANTED"
    | "MISSING"
    | "REVOKED"
    | "POLICY_OUTDATED"
    | "DEPENDENCY_REQUIRED";
  consentType?: "AI_PROCESSING" | "AI_CONTEXT_PROCESSING";
  policyVersion?: string | null;
  decidedAt?: string | null;
}

export interface AiConsentAuthorizations {
  chat: ConsentDecision;
  context: ConsentDecision;
  checkedAt: string;
}

export const parseAiConsentAuthorizations = (
  body: unknown,
): AiConsentAuthorizations => {
  const parsed = consentSchema.safeParse(body);
  if (!parsed.success)
    throw new ConsentUnavailableError("Care consent response is invalid");
  return parsed.data;
};

export interface ConsentClient {
  snapshot(
    bearerToken: string,
    correlationId: string,
  ): Promise<AiConsentAuthorizations>;
}

const assertAiConsent = async (
  client: ConsentClient,
  bearer: string,
  correlationId: string,
  level: "chat" | "context",
) => {
  let decision: ConsentDecision;
  try {
    decision = (await client.snapshot(bearer, correlationId))[level];
  } catch (error) {
    if (error instanceof UnauthorizedException) throw error;
    throw new ServiceUnavailableException({ code: "CONSENT_UNAVAILABLE" });
  }
  if (!decision.authorized)
    throw new ForbiddenException({
      code:
        level === "chat"
          ? "AI_CONSENT_REQUIRED"
          : "AI_CONTEXT_CONSENT_REQUIRED",
    });
  return decision;
};

export const assertAiProcessingConsent = (
  client: ConsentClient,
  bearer: string,
  correlationId: string,
) => assertAiConsent(client, bearer, correlationId, "chat");

export const assertAiContextProcessingConsent = (
  client: ConsentClient,
  bearer: string,
  correlationId: string,
) => assertAiConsent(client, bearer, correlationId, "context");

export class ConsentUnavailableError extends Error {}
