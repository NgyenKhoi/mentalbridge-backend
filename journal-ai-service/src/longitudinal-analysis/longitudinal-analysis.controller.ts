import {
  Controller,
  Get,
  HttpCode,
  Param,
  Post,
  Query,
  Req,
  Res,
} from "@nestjs/common";
import type { LongitudinalRequest } from "./longitudinal-analysis.types.js";
import { LongitudinalAnalysisService } from "./longitudinal-analysis.service.js";

@Controller("api/v1/longitudinal-analysis-jobs")
export class LongitudinalAnalysisController {
  constructor(private readonly service: LongitudinalAnalysisService) {}

  @Post()
  @HttpCode(202)
  async create(
    @Req() request: LongitudinalRequest,
    @Res({ passthrough: true })
    response: { setHeader(name: string, value: string): void },
  ) {
    const job = await this.service.create(request);
    response.setHeader(
      "Location",
      `/api/v1/longitudinal-analysis-jobs/${job.jobId}`,
    );
    return job;
  }

  @Get(":jobId")
  get(@Req() request: LongitudinalRequest, @Param("jobId") jobId: string) {
    return this.service.get(request, jobId);
  }
}

@Controller("internal/v1/users")
export class LongitudinalAnalysisConsumerController {
  constructor(private readonly service: LongitudinalAnalysisService) {}

  @Get(":userId/longitudinal-analyses/:analysisId")
  get(
    @Req() request: LongitudinalRequest,
    @Param("userId") userId: string,
    @Param("analysisId") analysisId: string,
    @Query("purpose") purpose: string | undefined,
  ) {
    return this.service.getForCare(request, userId, analysisId, purpose);
  }
}
