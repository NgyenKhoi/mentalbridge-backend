import SwaggerParser from '@apidevtools/swagger-parser';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';

const contractPath = fileURLToPath(
  new URL('../../contracts/openapi/content-notification-service.yaml', import.meta.url),
);
const contract = await SwaggerParser.validate(contractPath);

const expectedImplemented = new Set([
  'GET /health/live',
  'GET /health/ready',
  'GET /api/v1/resources',
  'POST /api/v1/resources',
  'GET /api/v1/resources/admin/list',
  'GET /api/v1/resources/admin/{id}',
  'GET /api/v1/resources/{id}',
  'GET /api/v1/resource-progress',
  'PUT /api/v1/resource-progress/{resourceId}/{localDate}',
  'GET /api/v1/resource-rewards',
  'PUT /api/v1/resource-rewards',
  'GET /api/v1/achievements',
  'POST /api/v1/achievements/evaluations',
  'PUT /api/v1/achievements/preference',
  'PUT /api/v1/resource-journeys/{localDate}',
  'GET /api/v1/resource-bookmarks',
  'PUT /api/v1/resource-bookmarks/{resourceId}',
  'DELETE /api/v1/resource-bookmarks/{resourceId}',
  'GET /api/v1/resource-bingo/{weekStart}',
  'PUT /api/v1/resource-bingo/{weekStart}/plan-sync',
  'GET /api/v1/resource-completion-evidence',
  'PUT /api/v1/resource-bingo/{weekStart}/items/{position}/self-confirmation',
  'PATCH /api/v1/resources/{id}',
  'DELETE /api/v1/resources/{id}',
  'POST /api/v1/resources/{id}/publish',
  'POST /api/v1/resources/{id}/review',
  'POST /api/v1/resources/{id}/versions',
  'POST /api/v1/resources/{id}/archive',
  'POST /api/v1/resources/{id}/versions/{contentVersion}/eligibility-publications',
  'POST /api/v1/resources/{id}/versions/{contentVersion}/eligibility-publications/withdrawal',
  'POST /internal/v1/resource-eligibility:resolve',
  'POST /internal/v1/resources/current-versions:resolve',
  'GET /api/v1/safety-directory/admin/entries',
  'POST /api/v1/safety-directory/admin/entries',
  'PATCH /api/v1/safety-directory/admin/entries/{entryId}',
  'POST /api/v1/safety-directory/admin/entries/{entryId}/review',
  'POST /api/v1/safety-directory/admin/entries/{entryId}/deactivate',
  'POST /api/v1/safety-directory:lookup',
  'GET /api/v1/notification-preferences',
  'PATCH /api/v1/notification-preferences',
  'PUT /api/v1/push-devices/{installationId}',
  'DELETE /api/v1/push-devices/{installationId}',
  'GET /api/v1/wellbeing-digest/preview',
  'GET /api/v1/reminder-overview',
  'GET /api/v1/notifications',
  'GET /internal/v1/notifications/{notificationId}/live-eligibility',
  'PATCH /api/v1/notifications/{notificationId}/read',
  'POST /api/v1/notifications/mark-all-read',
  'DELETE /api/v1/notifications/{notificationId}',
  'GET /api/v1/admin/notifications/summary',
]);

const implementedResponses = new Map([
  ['GET /health/live', new Set(['200'])],
  ['GET /health/ready', new Set(['200', '503'])],
  ['GET /api/v1/resources', new Set(['200', '400'])],
  ['POST /api/v1/resources', new Set(['201', '400', '401', '403', '409', '422'])],
  ['GET /api/v1/resources/admin/list', new Set(['200', '400', '401', '403', '503'])],
  ['GET /api/v1/resources/admin/{id}', new Set(['200', '400', '401', '403', '404'])],
  ['GET /api/v1/resources/{id}', new Set(['200', '400', '404'])],
  ['GET /api/v1/resource-progress', new Set(['200', '401', '422', '503'])],
  [
    'PUT /api/v1/resource-progress/{resourceId}/{localDate}',
    new Set(['200', '401', '404', '409', '422', '503']),
  ],
  ['GET /api/v1/resource-rewards', new Set(['200', '401', '503'])],
  ['PUT /api/v1/resource-rewards', new Set(['200', '401', '422', '503'])],
  ['GET /api/v1/achievements', new Set(['200', '401', '422', '503'])],
  ['POST /api/v1/achievements/evaluations', new Set(['200', '401', '403', '503'])],
  [
    'PUT /api/v1/achievements/preference',
    new Set(['200', '400', '401', '412', '422', '428', '503']),
  ],
  ['PUT /api/v1/resource-journeys/{localDate}', new Set(['200', '401', '404', '422', '503'])],
  ['GET /api/v1/resource-bookmarks', new Set(['200', '401', '503'])],
  ['PUT /api/v1/resource-bookmarks/{resourceId}', new Set(['200', '401', '404', '422', '503'])],
  ['DELETE /api/v1/resource-bookmarks/{resourceId}', new Set(['204', '401', '422', '503'])],
  ['GET /api/v1/resource-bingo/{weekStart}', new Set(['200', '401', '404', '422', '503'])],
  [
    'PUT /api/v1/resource-bingo/{weekStart}/plan-sync',
    new Set(['200', '401', '409', '422', '503']),
  ],
  ['GET /api/v1/resource-completion-evidence', new Set(['200', '401', '404', '422', '503'])],
  [
    'PUT /api/v1/resource-bingo/{weekStart}/items/{position}/self-confirmation',
    new Set(['200', '400', '401', '404', '409', '412', '422', '428', '503']),
  ],
  ['PATCH /api/v1/resources/{id}', new Set(['200', '400', '401', '403', '409', '422'])],
  ['DELETE /api/v1/resources/{id}', new Set(['204', '400', '401', '403', '409'])],
  ['POST /api/v1/resources/{id}/publish', new Set(['200', '400', '401', '403', '404', '409'])],
  ['POST /api/v1/resources/{id}/review', new Set(['200', '400', '401', '403', '409', '422'])],
  ['POST /api/v1/resources/{id}/versions', new Set(['200', '400', '401', '403', '409'])],
  ['POST /api/v1/resources/{id}/archive', new Set(['200', '400', '401', '403', '409'])],
  [
    'POST /api/v1/resources/{id}/versions/{contentVersion}/eligibility-publications',
    new Set(['201', '400', '401', '403', '404', '409', '422', '503']),
  ],
  [
    'POST /api/v1/resources/{id}/versions/{contentVersion}/eligibility-publications/withdrawal',
    new Set(['200', '400', '401', '403', '404', '409', '422', '503']),
  ],
  [
    'POST /internal/v1/resource-eligibility:resolve',
    new Set(['200', '400', '401', '403', '422', '503']),
  ],
  [
    'POST /internal/v1/resources/current-versions:resolve',
    new Set(['200', '400', '401', '403', '422', '503']),
  ],
  ['GET /api/v1/safety-directory/admin/entries', new Set(['200', '401', '403', '503'])],
  [
    'POST /api/v1/safety-directory/admin/entries',
    new Set(['201', '400', '401', '403', '409', '422', '503']),
  ],
  [
    'PATCH /api/v1/safety-directory/admin/entries/{entryId}',
    new Set(['200', '400', '401', '403', '409', '422', '503']),
  ],
  [
    'POST /api/v1/safety-directory/admin/entries/{entryId}/review',
    new Set(['200', '400', '401', '403', '409', '503']),
  ],
  [
    'POST /api/v1/safety-directory/admin/entries/{entryId}/deactivate',
    new Set(['200', '400', '401', '403', '409', '503']),
  ],
  ['POST /api/v1/safety-directory:lookup', new Set(['200', '422', '503'])],
  ['GET /api/v1/notification-preferences', new Set(['200', '401', '503'])],
  ['GET /api/v1/wellbeing-digest/preview', new Set(['200', '401', '403', '503'])],
  ['GET /api/v1/reminder-overview', new Set(['200', '401', '403', '409', '422', '503'])],
  [
    'PATCH /api/v1/notification-preferences',
    new Set(['200', '400', '401', '412', '422', '428', '503']),
  ],
  ['PUT /api/v1/push-devices/{installationId}', new Set(['200', '401', '422', '429', '503'])],
  [
    'DELETE /api/v1/push-devices/{installationId}',
    new Set(['204', '401', '404', '422', '429', '503']),
  ],
  ['GET /api/v1/notifications', new Set(['200', '401', '422', '503'])],
  [
    'GET /internal/v1/notifications/{notificationId}/live-eligibility',
    new Set(['200', '401', '403', '404', '422', '503']),
  ],
  [
    'PATCH /api/v1/notifications/{notificationId}/read',
    new Set(['200', '401', '404', '410', '422', '503']),
  ],
  ['POST /api/v1/notifications/mark-all-read', new Set(['200', '401', '503'])],
  ['DELETE /api/v1/notifications/{notificationId}', new Set(['204', '401', '404', '422', '503'])],
  ['GET /api/v1/admin/notifications/summary', new Set(['200', '401', '403', '503'])],
]);

const implementedMustBePublic = new Set([
  'GET /health/live',
  'GET /health/ready',
  'GET /api/v1/resources',
  'GET /api/v1/resources/{id}',
  'POST /api/v1/safety-directory:lookup',
]);
const implementedMustBeProtected = new Set(
  [...expectedImplemented].filter((operation) => !implementedMustBePublic.has(operation)),
);

const actualImplemented = new Set();
const actualPlanned = new Set();
const methods = ['get', 'post', 'put', 'patch', 'delete'];

for (const [path, pathItem] of Object.entries(contract.paths ?? {})) {
  const pathStatus = pathItem['x-mentalbridge-status'];
  if (!['implemented', 'planned', 'partial'].includes(pathStatus)) {
    throw new Error(
      `${path} must declare x-mentalbridge-status as implemented, planned, or partial`,
    );
  }

  for (const method of methods) {
    if (!pathItem[method]) continue;

    const operation = `${method.toUpperCase()} ${path}`;
    const operationStatus = pathItem[method]['x-mentalbridge-operation-status'];
    const effectiveStatus = operationStatus ?? pathStatus;

    if (effectiveStatus === 'partial') {
      throw new Error(
        `${operation} resolved to partial status — set x-mentalbridge-operation-status`,
      );
    }

    (effectiveStatus === 'implemented' ? actualImplemented : actualPlanned).add(operation);

    if (effectiveStatus === 'implemented') {
      const expectedCodes = implementedResponses.get(operation);
      if (
        expectedCodes &&
        !setsEqual(new Set(Object.keys(pathItem[method].responses ?? {})), expectedCodes)
      ) {
        throw new Error(`${operation} response statuses differ from the implemented boundary`);
      }
      if (implementedMustBePublic.has(operation) && pathItem[method].security) {
        throw new Error(`${operation} must remain public`);
      }
      if (implementedMustBeProtected.has(operation) && !pathItem[method].security) {
        throw new Error(`${operation} must declare bearer authentication`);
      }
    }
  }
}

if (!setsEqual(actualImplemented, expectedImplemented)) {
  const missing = [...expectedImplemented].filter((op) => !actualImplemented.has(op));
  const extra = [...actualImplemented].filter((op) => !expectedImplemented.has(op));
  throw new Error(
    `Content contract availability differs from implemented controllers. Missing: [${missing.join(', ')}]. Extra: [${extra.join(', ')}]`,
  );
}

for (const schemaName of ['CreateResourceRequest', 'UpdateResourceRequest']) {
  const schema = contract.components.schemas[schemaName];
  if (schema.properties?.sourceReviewStatus) {
    throw new Error(`${schemaName} must not expose the server-owned sourceReviewStatus field`);
  }
  if (schema.additionalProperties !== false) {
    throw new Error(`${schemaName} must reject unknown editorial input fields`);
  }
}

const adminDetailRequired = new Set(
  contract.components.schemas.AdminResourceDetail.allOf?.[1]?.required ?? [],
);
if (!adminDetailRequired.has('reviewDecision') || !adminDetailRequired.has('isCorrectionDraft')) {
  throw new Error('AdminResourceDetail must project exact review state and correction policy');
}

const domains = new Set(contract.components.schemas.ScreeningDomain.enum);
if (domains.has('GENERAL_WELLBEING') || domains.has('BOTH_SCREENED_DOMAINS')) {
  throw new Error('Pseudo-domains cannot enter Resource Eligibility v1');
}

const outcomes = new Set(contract.components.schemas.ResourceEligibilityOutcome.enum);
if (
  !setsEqual(
    outcomes,
    new Set(['ELIGIBLE', 'INELIGIBLE', 'STALE', 'WITHDRAWN', 'NOT_FOUND', 'UNAVAILABLE']),
  )
) {
  throw new Error('Resource eligibility outcomes differ from the frozen v1 boundary');
}

const liveEligibility = contract.components.schemas.NotificationLiveEligibility;
if (
  liveEligibility.additionalProperties !== false ||
  !setsEqual(new Set(liveEligibility.required), new Set(['notificationId'])) ||
  !setsEqual(new Set(Object.keys(liveEligibility.properties)), new Set(['notificationId'])) ||
  liveEligibility.properties.notificationId.format !== 'uuid'
) {
  throw new Error('NotificationLiveEligibility must expose only the exact UUID pointer');
}

const notificationSchema = JSON.parse(
  await readFile(
    new URL('../../contracts/events/content/notification-created-v1.schema.json', import.meta.url),
    'utf8',
  ),
);
const notificationFixture = JSON.parse(
  await readFile(
    new URL('../../contracts/fixtures/content/notification-created-v1.json', import.meta.url),
    'utf8',
  ),
);
const ajv = new Ajv2020({ strict: true, allErrors: true });
addFormats(ajv);
const validateNotification = ajv.compile(notificationSchema);
if (!validateNotification(notificationFixture)) {
  throw new Error(
    `Invalid notification creation fixture: ${ajv.errorsText(validateNotification.errors)}`,
  );
}
if (notificationFixture.aggregateId !== notificationFixture.payload.notificationId) {
  throw new Error('Notification creation aggregate must equal its notificationId');
}

console.log('Validated Content OpenAPI and specialist notification creation contract/fixture');

function setsEqual(left, right) {
  if (!right) return true;
  return left.size === right.size && [...left].every((value) => right.has(value));
}

const journeyDay =
  contract.components.schemas.ResourceJourneyRequest.properties.supportPlan.properties.currentDay;
if (journeyDay?.type !== 'integer' || journeyDay.minimum !== 1 || journeyDay.maximum !== 14) {
  throw new Error('Resource journeys must accept the bounded Care-authoritative cycle day');
}
