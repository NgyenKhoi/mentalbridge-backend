import { z } from "zod";
import { ChatProblem, type ChatRequest } from "./companion-chat.types.js";

export const uuid = z.uuid();

export const idempotencyKey = z.string().min(16).max(128);

export const defaultConversationTitle = "Cuộc trò chuyện mới";

export const conversationTitleSchema = z
  .string()
  .trim()
  .refine((title) => {
    const length = Array.from(title).length;
    return length >= 1 && length <= 80;
  });

export const createConversationSchema = z
  .object({
    title: conversationTitleSchema.optional(),
    opening: z.enum(["FROM_JOURNAL", "FROM_RESULT"]).optional(),
  })
  .strict();

export type ConversationOpening = NonNullable<
  z.infer<typeof createConversationSchema>["opening"]
>;

export const renameTitleSchema = z
  .object({ title: conversationTitleSchema })
  .strict();

const titleVersionSchema = z.string().regex(/^[A-Za-z0-9_-]{43}$/u);

export const renameTitleResultSchema = z
  .object({
    conversationId: uuid,
    title: conversationTitleSchema,
    titleVersion: titleVersionSchema,
  })
  .strict();

export const sendMessageSchema = z
  .object({
    message: z.string().trim().min(1).max(2_000),
    // Accepted temporarily for old clients, but deliberately ignored. The
    // persisted owner-scoped conversation context is authoritative.
    context: z.unknown().optional(),
  })
  .strict();

export const conversationContextSchema = z
  .object({
    sources: z
      .object({
        plan: z.boolean(),
        diary: z.boolean(),
        screening: z.boolean(),
        resourceIds: z
          .array(uuid)
          .max(20)
          .refine((ids) => new Set(ids).size === ids.length),
      })
      .strict(),
  })
  .strict();

export const requestOwner = (request: ChatRequest): string => {
  const value = request.principal?.accountId;
  if (!value || !uuid.safeParse(value).success)
    throw new ChatProblem(
      401,
      "AUTHENTICATION_REQUIRED",
      "Authentication is required",
    );
  return value;
};

export const header = (
  request: ChatRequest,
  name: string,
): string | undefined => {
  const value = request.headers[name.toLowerCase()];
  return Array.isArray(value) ? value[0] : value;
};

export const bearer = (request: ChatRequest): string => {
  const value = header(request, "authorization");
  if (!value?.startsWith("Bearer "))
    throw new ChatProblem(
      401,
      "AUTHENTICATION_REQUIRED",
      "Authentication is required",
    );
  return value.slice(7);
};
