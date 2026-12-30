import { UnauthorizedException } from "@nestjs/common";
import { z } from "zod";
import type { LongitudinalRequest } from "./longitudinal-analysis.types.js";

export const uuid = z.uuid();

export const idempotencyKeySchema = z.string().min(16).max(128);

const periodInputSchema = z
  .object({
    startAt: z.iso.datetime({ offset: true }),
    endAt: z.iso.datetime({ offset: true }),
  })
  .strict();

export const createRequestSchema = z
  .object({
    previousPeriod: periodInputSchema,
    currentPeriod: periodInputSchema,
    excludedJournalIds: z.array(uuid).max(100).default([]),
  })
  .strict();

export const requestOwner = (request: LongitudinalRequest): string => {
  const value = request.principal?.accountId;
  if (!value || !uuid.safeParse(value).success)
    throw new UnauthorizedException();
  return value;
};

export const requestHeader = (
  request: LongitudinalRequest,
  name: string,
): string | undefined => {
  const value = request.headers[name.toLowerCase()];
  return Array.isArray(value) ? value[0] : value;
};

export const bearerToken = (request: LongitudinalRequest): string => {
  const authorization = requestHeader(request, "authorization");
  if (!authorization?.startsWith("Bearer ")) throw new UnauthorizedException();
  return authorization.slice("Bearer ".length);
};
