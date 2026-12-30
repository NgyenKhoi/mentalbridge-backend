import { z } from "zod";
import { benchmarkCaseSchema, benchmarkDatasetSchema } from "./benchmark.js";

export const identifier = z.string().regex(/^[A-Za-z0-9._-]{1,96}$/);

export const version = z.string().regex(/^[A-Za-z0-9._-]{1,32}$/);

export const idempotencyKey = z.uuid();

export const privacyApprovalSchema = z
  .object({
    registry: z.literal("MB369_CURATED_REGISTRY"),
    approvalId: z.uuid(),
    approvedBy: z.string().trim().min(1).max(128),
    approvedAt: z.iso.datetime(),
    contentSha256: z.string().regex(/^[0-9a-f]{64}$/),
  })
  .strict();

export const createDatasetSchema = benchmarkDatasetSchema.extend({
  privacyApproval: privacyApprovalSchema,
});

export const createVersionSchema = z
  .object({
    version,
    description: z.string().trim().min(1).max(300),
    cases: z.array(benchmarkCaseSchema).min(1).max(200),
    privacyApproval: privacyApprovalSchema,
  })
  .strict();

export const runSchema = z
  .object({
    datasetId: identifier,
    datasetVersion: version,
    provider: z.enum(["GEMINI", "OPENAI", "BEDROCK"]),
    model: z.string().trim().min(1).max(128),
  })
  .strict();
