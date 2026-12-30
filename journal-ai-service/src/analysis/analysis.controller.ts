import {
  Controller,
  Get,
  HttpCode,
  Param,
  Post,
  Req,
  Res,
} from "@nestjs/common";
import type { AnalysisRequest } from "./analysis.types.js";
import { AnalysisService } from "./analysis.service.js";

@Controller("api/v1")
export class AnalysisController {
  constructor(private readonly service: AnalysisService) {}

  @Post("journals/:journalId/revisions/:revision/analysis-jobs")
  @HttpCode(202)
  async create(
    @Req() request: AnalysisRequest,
    @Param("journalId") journalId: string,
    @Param("revision") revision: string,
    @Res({ passthrough: true })
    response: { setHeader(name: string, value: string): void },
  ) {
    const job = await this.service.create(request, journalId, revision);
    response.setHeader("Location", `/api/v1/analysis-jobs/${job.jobId}`);
    return job;
  }

  @Get("analysis-jobs/:jobId")
  get(@Req() request: AnalysisRequest, @Param("jobId") jobId: string) {
    return this.service.get(request, jobId);
  }
}
