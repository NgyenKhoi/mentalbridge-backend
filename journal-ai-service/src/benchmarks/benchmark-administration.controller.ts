import {
  Body,
  Controller,
  Get,
  Headers,
  HttpCode,
  Param,
  Post,
  Req,
} from "@nestjs/common";
import type { AdministrationRequest } from "./benchmark-administration.types.js";
import { BenchmarkAdministrationService } from "./benchmark-administration.service.js";

@Controller("api/v1/admin/ai-benchmarks")
export class BenchmarkAdministrationController {
  constructor(private readonly service: BenchmarkAdministrationService) {}

  @Get("datasets")
  list(@Req() request: AdministrationRequest) {
    return this.service.list(request);
  }

  @Get("datasets/:datasetId/versions/:version")
  inspect(
    @Req() request: AdministrationRequest,
    @Param("datasetId") datasetId: string,
    @Param("version") datasetVersion: string,
  ) {
    return this.service.inspect(request, datasetId, datasetVersion);
  }

  @Post("datasets")
  create(
    @Req() request: AdministrationRequest,
    @Headers("idempotency-key") key: string | undefined,
    @Body() body: unknown,
  ) {
    return this.service.create(request, key, body);
  }

  @Post("datasets/:datasetId/versions/:version")
  createVersion(
    @Req() request: AdministrationRequest,
    @Headers("idempotency-key") key: string | undefined,
    @Param("datasetId") datasetId: string,
    @Param("version") sourceVersion: string,
    @Body() body: unknown,
  ) {
    return this.service.createVersion(
      request,
      key,
      datasetId,
      sourceVersion,
      body,
    );
  }

  @Post("datasets/:datasetId/versions/:version/archive")
  @HttpCode(200)
  archive(
    @Req() request: AdministrationRequest,
    @Headers("idempotency-key") key: string | undefined,
    @Param("datasetId") datasetId: string,
    @Param("version") datasetVersion: string,
  ) {
    return this.service.archive(request, key, datasetId, datasetVersion);
  }

  @Get("runs")
  listRuns(@Req() request: AdministrationRequest) {
    return this.service.listRuns(request);
  }

  @Post("runs")
  @HttpCode(202)
  run(
    @Req() request: AdministrationRequest,
    @Headers("idempotency-key") key: string | undefined,
    @Body() body: unknown,
  ) {
    return this.service.run(request, key, body);
  }

  @Get("runs/:runId")
  inspectRun(
    @Req() request: AdministrationRequest,
    @Param("runId") runId: string,
  ) {
    return this.service.inspectRun(request, runId);
  }

  @Get("runs/:runId/export")
  exportRun(
    @Req() request: AdministrationRequest,
    @Param("runId") runId: string,
  ) {
    return this.service.exportRun(request, runId);
  }
}
