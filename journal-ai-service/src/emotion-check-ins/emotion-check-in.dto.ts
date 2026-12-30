import { BadRequestException, UnauthorizedException } from "@nestjs/common";
import { z } from "zod";
import {
  type CheckInRequest,
  EMOTION_INFLUENCE_FACTORS,
  EMOTIONS,
} from "./emotion-check-in.types.js";

export const MAX_REVISIONS = 32;

export const uuid = z.uuid();

export const localDateSchema = z.iso.date();

export const timezoneSchema = z
  .string()
  .min(1)
  .max(64)
  .refine((value) => {
    try {
      new Intl.DateTimeFormat("en-US", { timeZone: value }).format();
      return true;
    } catch {
      return false;
    }
  });

const factorOrder = new Map(
  EMOTION_INFLUENCE_FACTORS.map((factor, index) => [factor, index]),
);

const factorsSchema = z
  .array(z.enum(EMOTION_INFLUENCE_FACTORS))
  .max(3)
  .refine((value) => new Set(value).size === value.length)
  .transform((value) =>
    [...value].sort(
      (left, right) =>
        (factorOrder.get(left) ?? 0) - (factorOrder.get(right) ?? 0),
    ),
  )
  .optional()
  .default([]);

const noteSchema = z
  .string()
  .trim()
  .min(1)
  .max(500)
  .nullable()
  .optional()
  .default(null);

export const valueSchema = z
  .object({
    emotion: z.enum(EMOTIONS),
    intensity: z.number().int().min(1).max(5),
    factors: factorsSchema,
    note: noteSchema,
  })
  .strict();

export const createSchema = valueSchema
  .extend({ localDate: localDateSchema, timezone: timezoneSchema })
  .strict();

export const listSchema = z
  .object({
    limit: z.coerce.number().int().min(1).max(90).default(30),
    before: localDateSchema.optional(),
  })
  .strict();

export const contextQuerySchema = z
  .object({
    purpose: z.literal("AI_REFLECTION"),
    limit: z.coerce.number().int().min(1).max(30).default(14),
  })
  .strict();

export const progressQuerySchema = z
  .object({
    timezone: timezoneSchema,
  })
  .strict();

export const idempotencyKeySchema = z.string().min(16).max(128);

export const revisionHeaderSchema = z.coerce
  .number()
  .int()
  .min(1)
  .max(MAX_REVISIONS);

export const owner = (request: CheckInRequest): string => {
  const accountId = request.principal?.accountId;
  if (!accountId || !uuid.safeParse(accountId).success)
    throw new UnauthorizedException();
  return accountId;
};

const header = (request: CheckInRequest, name: string): string | undefined => {
  const value = request.headers[name.toLowerCase()];
  return Array.isArray(value) ? value[0] : value;
};

export const requiredHeader = (
  request: CheckInRequest,
  name: string,
  schema: z.ZodType,
): unknown => {
  const parsed = schema.safeParse(header(request, name));
  if (!parsed.success) throw new BadRequestException();
  return parsed.data;
};

export const bearerToken = (request: CheckInRequest): string => {
  const authorization = header(request, "authorization");
  if (!authorization?.startsWith("Bearer ")) throw new UnauthorizedException();
  return authorization.slice("Bearer ".length);
};
