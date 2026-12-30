import { UnauthorizedException } from "@nestjs/common";
import { z } from "zod";
import type { AnalysisRequest } from "./analysis.types.js";

export const uuid = z.uuid();

export const revisionSchema = z.coerce.number().int().min(1).max(200);

export const idempotencyKeySchema = z.string().min(16).max(128);

export const requestOwner = (request: AnalysisRequest): string => {
  const value = request.principal?.accountId;
  if (!value || !uuid.safeParse(value).success)
    throw new UnauthorizedException();
  return value;
};

export const requestHeader = (
  request: AnalysisRequest,
  name: string,
): string | undefined => {
  const value = request.headers[name.toLowerCase()];
  return Array.isArray(value) ? value[0] : value;
};

export const bearerToken = (request: AnalysisRequest): string => {
  const authorization = requestHeader(request, "authorization");
  if (!authorization?.startsWith("Bearer ")) throw new UnauthorizedException();
  return authorization.slice("Bearer ".length);
};
