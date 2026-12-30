import { Injectable, UnauthorizedException } from "@nestjs/common";
import type { ServiceConfiguration as Configuration } from "../configuration/configuration.js";
import {
  type AiConsentAuthorizations,
  type ConsentClient,
  ConsentUnavailableError,
  parseAiConsentAuthorizations,
} from "./ai-consent.js";

@Injectable()
export class CareConsentClient implements ConsentClient {
  constructor(private readonly configuration: Configuration) {}

  async snapshot(
    bearer: string,
    correlationId: string,
  ): Promise<AiConsentAuthorizations> {
    let response: Response;
    try {
      response = await fetch(
        new URL(
          "/api/v1/consents/ai-authorizations",
          this.configuration.CARE_BASE_URL,
        ),
        {
          headers: {
            authorization: `Bearer ${bearer}`,
            "x-correlation-id": correlationId,
          },
          signal: AbortSignal.timeout(this.configuration.CARE_TIMEOUT_MS),
        },
      );
    } catch (error) {
      throw new ConsentUnavailableError("Care consent is unavailable", {
        cause: error,
      });
    }
    if (response.status === 401) throw new UnauthorizedException();
    if (!response.ok)
      throw new ConsentUnavailableError("Care consent is unavailable");
    if (
      !response.headers
        .get("cache-control")
        ?.split(",")
        .some((directive) => directive.trim().toLowerCase() === "no-store")
    )
      throw new ConsentUnavailableError("Care consent response is invalid");
    let body: unknown;
    try {
      body = await response.json();
    } catch {
      throw new ConsentUnavailableError("Care consent response is invalid");
    }
    return parseAiConsentAuthorizations(body);
  }
}
