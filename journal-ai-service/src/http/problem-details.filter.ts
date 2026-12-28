import {
  type ArgumentsHost,
  Catch,
  type ExceptionFilter,
  HttpException,
  HttpStatus,
} from "@nestjs/common";

interface ErrorResponse {
  status(code: number): ErrorResponse;
  setHeader(name: string, value: string): void;
  json(body: ProblemDetails): void;
}

interface ErrorRequest {
  readonly id?: string;
}

interface ProblemDetails {
  readonly type: string;
  readonly title: string;
  readonly status: number;
  readonly code: string;
  readonly correlationId: string;
}

interface SafeHttpProblem {
  readonly code?: unknown;
  readonly title?: unknown;
  readonly type?: unknown;
}

interface ProblemDefinition {
  readonly type: string;
  readonly title: string;
  readonly code: string;
}

const definitions: Readonly<Record<number, ProblemDefinition>> = {
  [HttpStatus.BAD_REQUEST]: {
    type: "https://mentalbridge.dev/problems/validation-failed",
    title: "Request validation failed",
    code: "VALIDATION_FAILED",
  },
  [HttpStatus.UNAUTHORIZED]: {
    type: "https://mentalbridge.dev/problems/authentication-required",
    title: "Authentication is required",
    code: "AUTHENTICATION_REQUIRED",
  },
  [HttpStatus.FORBIDDEN]: {
    type: "https://mentalbridge.dev/problems/access-denied",
    title: "Access is denied",
    code: "ACCESS_DENIED",
  },
  [HttpStatus.NOT_FOUND]: {
    type: "https://mentalbridge.dev/problems/resource-not-found",
    title: "Resource was not found",
    code: "RESOURCE_NOT_FOUND",
  },
  [HttpStatus.CONFLICT]: {
    type: "https://mentalbridge.dev/problems/conflict",
    title: "The request conflicts with current state",
    code: "CONFLICT",
  },
  [HttpStatus.PRECONDITION_FAILED]: {
    type: "https://mentalbridge.dev/problems/precondition-failed",
    title: "A request precondition failed",
    code: "PRECONDITION_FAILED",
  },
  [HttpStatus.PAYLOAD_TOO_LARGE]: {
    type: "https://mentalbridge.dev/problems/payload-too-large",
    title: "The request body is too large",
    code: "PAYLOAD_TOO_LARGE",
  },
  [HttpStatus.UNPROCESSABLE_ENTITY]: {
    type: "https://mentalbridge.dev/problems/unprocessable-request",
    title: "The request cannot be processed",
    code: "UNPROCESSABLE_REQUEST",
  },
  [HttpStatus.SERVICE_UNAVAILABLE]: {
    type: "https://mentalbridge.dev/problems/dependency-unavailable",
    title: "A required dependency is unavailable",
    code: "DEPENDENCY_UNAVAILABLE",
  },
};

const internalError: ProblemDefinition = {
  type: "https://mentalbridge.dev/problems/internal-error",
  title: "An internal error occurred",
  code: "INTERNAL_ERROR",
};

const isBodyTooLarge = (exception: unknown): boolean =>
  exception instanceof Error &&
  "type" in exception &&
  exception.type === "entity.too.large";

@Catch()
export class ProblemDetailsFilter implements ExceptionFilter {
  catch(exception: unknown, host: ArgumentsHost): void {
    const http = host.switchToHttp();
    const request = http.getRequest<ErrorRequest>();
    const response = http.getResponse<ErrorResponse>();
    const status =
      exception instanceof HttpException
        ? exception.getStatus()
        : isBodyTooLarge(exception)
          ? HttpStatus.PAYLOAD_TOO_LARGE
          : HttpStatus.INTERNAL_SERVER_ERROR;
    const fallback = definitions[status] ?? internalError;
    const supplied =
      exception instanceof HttpException &&
      typeof exception.getResponse() === "object"
        ? (exception.getResponse() as SafeHttpProblem)
        : {};
    const definition = {
      type:
        typeof supplied.type === "string" && supplied.type.length <= 200
          ? supplied.type
          : fallback.type,
      title:
        typeof supplied.title === "string" && supplied.title.length <= 160
          ? supplied.title
          : fallback.title,
      code:
        typeof supplied.code === "string" &&
        /^[A-Z0-9_]{1,96}$/.test(supplied.code)
          ? supplied.code
          : fallback.code,
    };

    response.setHeader("Content-Type", "application/problem+json");
    response.status(status).json({
      ...definition,
      status,
      correlationId: request.id ?? "unavailable",
    });
  }
}
