import {
  Controller,
  Delete,
  Get,
  Param,
  Patch,
  Post,
  Query,
  Req,
  Res,
} from "@nestjs/common";
import type { CheckInRequest } from "./emotion-check-in.types.js";
import { EmotionCheckInService } from "./emotion-check-in.service.js";

@Controller("api/v1/emotion-check-ins")
export class EmotionCheckInController {
  constructor(private readonly service: EmotionCheckInService) {}

  @Post()
  async create(
    @Req() request: CheckInRequest,
    @Res({ passthrough: true })
    response: { setHeader(name: string, value: string): void },
  ) {
    const value = await this.service.create(request);
    response.setHeader(
      "Location",
      `/api/v1/emotion-check-ins/${value.localDate}`,
    );
    return value;
  }

  @Get()
  list(
    @Req() request: CheckInRequest,
    @Query() query: Record<string, string | undefined>,
  ) {
    return this.service.list(request, query);
  }

  @Get(":localDate")
  get(@Req() request: CheckInRequest, @Param("localDate") localDate: string) {
    return this.service.get(request, localDate);
  }

  @Patch(":localDate")
  update(
    @Req() request: CheckInRequest,
    @Param("localDate") localDate: string,
  ) {
    return this.service.update(request, localDate);
  }

  @Get(":localDate/completion-evidence")
  completionEvidence(
    @Req() request: CheckInRequest,
    @Param("localDate") localDate: string,
    @Res({ passthrough: true })
    response: { setHeader(name: string, value: string): void },
  ) {
    response.setHeader("Cache-Control", "no-store");
    return this.service.completionEvidence(request, localDate);
  }

  @Delete(":localDate")
  remove(
    @Req() request: CheckInRequest,
    @Param("localDate") localDate: string,
  ) {
    return this.service.remove(request, localDate);
  }
}

@Controller("api/v1/emotion-check-in-context")
export class EmotionCheckInContextController {
  constructor(private readonly service: EmotionCheckInService) {}

  @Get()
  context(
    @Req() request: CheckInRequest,
    @Query() query: Record<string, string | undefined>,
  ) {
    return this.service.context(request, query);
  }
}

@Controller("api/v1/emotion-check-in-progress")
export class EmotionCheckInProgressController {
  constructor(private readonly service: EmotionCheckInService) {}

  @Get()
  progress(
    @Req() request: CheckInRequest,
    @Query() query: Record<string, string | undefined>,
  ) {
    return this.service.progress(request, query);
  }
}
