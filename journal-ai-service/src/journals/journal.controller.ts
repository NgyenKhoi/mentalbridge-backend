import {
  Controller,
  Delete,
  Get,
  Inject,
  Param,
  Patch,
  Post,
  Query,
  Req,
  Res,
} from "@nestjs/common";
import type { Request } from "./journal.types.js";
import { JournalService } from "./journal.service.js";

@Controller("api/v1/journals")
export class JournalController {
  constructor(
    @Inject(JournalService) private readonly service: JournalService,
  ) {}
  @Post() async create(
    @Req() request: Request,
    @Res({ passthrough: true })
    response: {
      setHeader(name: string, value: string): void;
    },
  ) {
    const entry = await this.service.create(request);
    response.setHeader("Location", `/api/v1/journals/${entry.id}`);
    return entry;
  }
  @Get() list(
    @Req() request: Request,
    @Query() query: Record<string, string | undefined>,
  ) {
    return this.service.list(request, query);
  }
  @Get(":journalId") detail(
    @Req() request: Request,
    @Param("journalId") id: string,
  ) {
    return this.service.detail(request, id);
  }
  @Patch(":journalId") revise(
    @Req() request: Request,
    @Param("journalId") id: string,
  ) {
    return this.service.revise(request, id);
  }
  @Get(":journalId/completion-evidence") completionEvidence(
    @Req() request: Request,
    @Param("journalId") id: string,
    @Res({ passthrough: true })
    response: { setHeader(name: string, value: string): void },
  ) {
    response.setHeader("Cache-Control", "no-store");
    return this.service.completionEvidence(request, id);
  }
  @Delete(":journalId") remove(
    @Req() request: Request,
    @Param("journalId") id: string,
  ) {
    return this.service.remove(request, id);
  }
}
