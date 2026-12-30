import { BadRequestException, UnauthorizedException } from "@nestjs/common";
import { z } from "zod";
import type { Entry, JournalCursor, Request } from "./journal.types.js";

export const uuid = z.uuid();

export const moodSchema = z.enum(["GREAT", "GOOD", "OKAY", "LOW", "VERY_LOW"]);

const journalTextSchema = z
  .string()
  .min(1)
  .max(12_000)
  .refine((text) => text.trim().length > 0, "Journal text cannot be blank");

const tagsSchema = z
  .array(z.string().trim().min(1).max(40))
  .max(20)
  .refine((tags) => new Set(tags).size === tags.length);

export const createSchema = z
  .object({
    clientEntryId: uuid,
    occurredAt: z.iso.datetime({ offset: true }),
    content: z.object({ text: journalTextSchema }).strict(),
    mood: moodSchema.optional(),
    tags: tagsSchema.default([]),
  })
  .strict();

export const reviseSchema = z
  .object({
    content: z.object({ text: journalTextSchema }).strict(),
    mood: moodSchema.optional(),
    tags: tagsSchema.optional(),
  })
  .strict();

export const listSchema = z
  .object({
    limit: z.coerce.number().int().min(1).max(50).default(20),
    cursor: z.string().min(1).max(512).optional(),
  })
  .strict();

export const idempotencyKeySchema = z.string().min(16).max(128);

export const revisionHeaderSchema = z.coerce.number().int().min(1);

const header = (request: Request, name: string): string | undefined => {
  const value = request.headers[name.toLowerCase()];
  return Array.isArray(value) ? value[0] : value;
};

export const owner = (request: Request): string => {
  const value = request.principal?.accountId;
  if (!value || !uuid.safeParse(value).success)
    throw new UnauthorizedException();
  return value;
};

export const requiredHeader = (
  request: Request,
  name: string,
  schema: z.ZodType<string | number>,
): string | number => {
  const result = schema.safeParse(header(request, name));
  if (!result.success) throw new BadRequestException();
  return result.data;
};

export const decodeCursor = (
  value: string | undefined,
): JournalCursor | undefined => {
  if (!value) return undefined;
  try {
    const parsed = z
      .object({
        occurredAt: z.iso.datetime(),
        createdAt: z.iso.datetime(),
        id: uuid,
      })
      .strict()
      .parse(JSON.parse(Buffer.from(value, "base64url").toString("utf8")));
    return {
      sortOccurredAt: new Date(parsed.occurredAt),
      sortCreatedAt: new Date(parsed.createdAt),
      entryId: parsed.id,
    };
  } catch {
    throw new BadRequestException();
  }
};

export const encodeCursor = (entry: Entry): string =>
  Buffer.from(
    JSON.stringify({
      occurredAt: entry.cursor.sortOccurredAt.toISOString(),
      createdAt: entry.cursor.sortCreatedAt.toISOString(),
      id: entry.cursor.entryId,
    }),
  ).toString("base64url");
