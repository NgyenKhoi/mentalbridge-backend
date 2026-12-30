import {
  Controller,
  Delete,
  Get,
  HttpCode,
  Param,
  Post,
  Put,
  Req,
  Res,
} from "@nestjs/common";
import type { ChatRequest } from "./companion-chat.types.js";
import { CompanionChatService } from "./companion-chat.service.js";

@Controller("api/v1/ai-companion/conversations")
export class CompanionChatController {
  constructor(private readonly service: CompanionChatService) {}

  @Post()
  create(@Req() request: ChatRequest) {
    return this.service.create(request);
  }

  @Get()
  list(@Req() request: ChatRequest) {
    return this.service.list(request);
  }

  @Get(":conversationId")
  get(
    @Req() request: ChatRequest,
    @Param("conversationId") conversationId: string,
  ) {
    return this.service.get(request, conversationId);
  }

  @Post(":conversationId/messages")
  send(
    @Req() request: ChatRequest,
    @Param("conversationId") conversationId: string,
  ) {
    return this.service.send(request, conversationId);
  }

  @Put(":conversationId/context")
  updateContext(
    @Req() request: ChatRequest,
    @Param("conversationId") conversationId: string,
    @Res({ passthrough: true })
    response: { setHeader(name: string, value: string): void },
  ) {
    response.setHeader("Cache-Control", "no-store");
    return this.service.updateContext(request, conversationId);
  }

  @Put(":conversationId/title")
  async rename(
    @Req() request: ChatRequest,
    @Param("conversationId") conversationId: string,
    @Res({ passthrough: true })
    response: { setHeader(name: string, value: string): void },
  ) {
    response.setHeader("Cache-Control", "no-store");
    const result = await this.service.rename(request, conversationId);
    response.setHeader("ETag", `"${result.titleVersion}"`);
    return result;
  }

  @Delete(":conversationId")
  @HttpCode(204)
  delete(
    @Req() request: ChatRequest,
    @Param("conversationId") conversationId: string,
  ) {
    return this.service.delete(request, conversationId);
  }
}
