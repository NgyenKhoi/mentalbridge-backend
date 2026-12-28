import "reflect-metadata";

import type { IncomingMessage } from "node:http";

import type { INestApplication } from "@nestjs/common";
import { NestFactory } from "@nestjs/core";
import type { NestExpressApplication } from "@nestjs/platform-express";

import { AppModule, type ApplicationDependencies } from "./app.module.js";
import {
  loadConfiguration,
  type ServiceConfiguration,
} from "./configuration/configuration.js";
import { VoiceGlobalFilter } from "./companion-voice/voice-session-boundary.js";

const isBenchmarkDatasetJson = (request: IncomingMessage): boolean =>
  /^\/api\/v1\/admin\/ai-benchmarks\/datasets(?:[/?]|$)/.test(
    request.url ?? "",
  ) && /^application\/json\b/i.test(request.headers["content-type"] ?? "");

export const createApplication = async (
  configuration: ServiceConfiguration = loadConfiguration(),
  dependencies: ApplicationDependencies = {},
): Promise<INestApplication> => {
  const app = await NestFactory.create<NestExpressApplication>(
    AppModule.register(configuration, dependencies),
    { logger: false },
  );
  // 200 cases of 10,000 characters need about 6 MB of UTF-8.
  app.useBodyParser("json", { limit: "8mb", type: isBenchmarkDatasetJson });
  // Nest skips its own JSON parser once one is registered.
  app.useBodyParser("json");
  app.useGlobalFilters(new VoiceGlobalFilter());
  return app;
};
