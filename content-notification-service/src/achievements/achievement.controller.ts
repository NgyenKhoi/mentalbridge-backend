import {
  Body,
  Controller,
  Get,
  Headers,
  HttpCode,
  HttpException,
  HttpStatus,
  Inject,
  Post,
  Put,
  Query,
  Res,
  ServiceUnavailableException,
  UnprocessableEntityException,
  UseGuards,
} from '@nestjs/common';
import { randomUUID } from 'node:crypto';
import type { Response } from 'express';

import {
  ACHIEVEMENT_SERVICE_TOKEN,
  NOTIFICATION_PREFERENCE_SERVICE_TOKEN,
  REMINDER_MATERIALIZATION_SERVICE_TOKEN,
} from '../application.tokens.js';
import { CurrentUser } from '../auth/current-user.decorator.js';
import { JwtAuthGuard } from '../auth/jwt-auth.guard.js';
import type { AuthenticatedUser } from '../auth/jwt.strategy.js';
import { Roles } from '../auth/roles.decorator.js';
import { RolesGuard } from '../auth/roles.guard.js';
import type { NotificationPreferenceService } from '../notification-preferences/notification-preference.service.js';
import type { ReminderMaterializationService } from '../reminders/reminder-materialization.service.js';
import { AchievementPreferenceUpdateSchema, AchievementTimezoneSchema } from './achievement.dto.js';
import { AchievementPreferenceVersionMismatchError } from './achievement.repository.js';
import type { AchievementService } from './achievement.service.js';
import type { AchievementCollection } from './achievement.types.js';

const ETAG_PATTERN = /^"(0|[1-9]\d*)"$/;

function problem(status: number, code: string, title: string): Record<string, unknown> {
  return { type: `https://mentalbridge.io/errors/${code}`, title, status, code };
}

function noStore(response: Response, version: string): void {
  response.setHeader('Cache-Control', 'private, no-store');
  response.setHeader('ETag', `"${version}"`);
}

@Controller('api/v1/achievements')
@UseGuards(JwtAuthGuard)
export class AchievementController {
  // shortcut: per-process guard, a second instance may evaluate the same owner concurrently (recordEarned locks the owner row, so no duplicate notice)
  private readonly evaluating = new Set<string>();

  constructor(
    @Inject(ACHIEVEMENT_SERVICE_TOKEN)
    private readonly service: AchievementService,
    @Inject(NOTIFICATION_PREFERENCE_SERVICE_TOKEN)
    private readonly preferences: NotificationPreferenceService,
    @Inject(REMINDER_MATERIALIZATION_SERVICE_TOKEN)
    private readonly materialization: ReminderMaterializationService,
  ) {}

  @Post('evaluations')
  @HttpCode(HttpStatus.OK)
  @UseGuards(RolesGuard)
  @Roles('USER')
  async evaluate(
    @CurrentUser() user: AuthenticatedUser,
    @Headers('x-correlation-id') correlationId: string | undefined,
    @Res({ passthrough: true }) response: Response,
  ): Promise<{ notified: number }> {
    response.setHeader('Cache-Control', 'private, no-store');
    if (this.evaluating.has(user.accountId)) return { notified: 0 };
    this.evaluating.add(user.accountId);
    try {
      const preferences = await this.preferences.get(user.accountId, 'USER');
      const notified = await this.materialization.materializeAchievements(
        user.accountId,
        preferences,
        correlationId ?? randomUUID(),
      );
      return { notified };
    } catch (error) {
      if (error instanceof HttpException) throw error;
      throw new ServiceUnavailableException();
    } finally {
      this.evaluating.delete(user.accountId);
    }
  }

  @Get()
  async read(
    @CurrentUser() user: AuthenticatedUser,
    @Query('timezone') timezoneValue: string,
    @Res({ passthrough: true }) response: Response,
    @Query('garden') gardenValue?: string,
  ): Promise<AchievementCollection> {
    const timezone = AchievementTimezoneSchema.safeParse(timezoneValue);
    if (!timezone.success || (gardenValue !== undefined && gardenValue !== 'true')) {
      throw new UnprocessableEntityException(
        problem(422, 'ACHIEVEMENT_VALIDATION_FAILED', 'Achievement request is invalid'),
      );
    }
    const result = await this.service.read(user.accountId, timezone.data, gardenValue === 'true');
    noStore(response, result.preferenceVersion);
    return result;
  }

  @Put('preference')
  async setVisibility(
    @CurrentUser() user: AuthenticatedUser,
    @Query('timezone') timezoneValue: string,
    @Headers('if-match') ifMatch: string | undefined,
    @Body() bodyValue: unknown,
    @Res({ passthrough: true }) response: Response,
  ): Promise<AchievementCollection> {
    if (!ifMatch) {
      throw new HttpException(
        problem(428, 'ACHIEVEMENT_VERSION_REQUIRED', 'If-Match is required'),
        428,
      );
    }
    const match = ETAG_PATTERN.exec(ifMatch);
    if (!match) {
      throw new HttpException(
        problem(400, 'INVALID_IF_MATCH', 'If-Match must be a quoted non-negative integer'),
        HttpStatus.BAD_REQUEST,
      );
    }
    const timezone = AchievementTimezoneSchema.safeParse(timezoneValue);
    const body = AchievementPreferenceUpdateSchema.safeParse(bodyValue);
    if (!timezone.success || !body.success) {
      throw new UnprocessableEntityException(
        problem(422, 'ACHIEVEMENT_VALIDATION_FAILED', 'Achievement preference is invalid'),
      );
    }
    try {
      const result = await this.service.setVisibility(
        user.accountId,
        timezone.data,
        body.data.visibilityState,
        match[1],
      );
      noStore(response, result.preferenceVersion);
      return result;
    } catch (error) {
      if (error instanceof AchievementPreferenceVersionMismatchError) {
        throw new HttpException(
          problem(412, 'ACHIEVEMENT_VERSION_MISMATCH', 'Achievement preference changed elsewhere'),
          HttpStatus.PRECONDITION_FAILED,
        );
      }
      throw error;
    }
  }
}
