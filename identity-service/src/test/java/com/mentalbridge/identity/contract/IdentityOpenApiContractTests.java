package com.mentalbridge.identity.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.mentalbridge.identity.account.AdministrationAuditService;
import com.mentalbridge.identity.retention.RetentionOwnerService;

import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.ParseOptions;

class IdentityOpenApiContractTests {

	private static final Set<String> IMPLEMENTED_OPERATIONS = Set.of(
			"GET /internal/v1/accounts/{accountId}/authorization",
			"POST /internal/v1/community-chat/account-authorizations",
			"POST /api/v1/auth/registrations",
			"POST /api/v1/auth/email-verifications",
			"POST /api/v1/auth/email-verification-requests",
			"POST /api/v1/auth/login",
			"POST /api/v1/auth/google",
			"POST /api/v1/auth/refresh",
			"POST /api/v1/auth/logout",
			"POST /api/v1/auth/logout-all",
			"POST /api/v1/auth/password-recovery-requests",
			"POST /api/v1/auth/password-resets",
			"PUT /api/v1/account/password",
			"GET /api/v1/account",
			"GET /internal/v1/notification-delivery-contacts/{accountId}",
			"GET /internal/v1/accounts/{accountId}/verified-email",
			"GET /api/v1/admin/accounts",
			"GET /api/v1/admin/accounts/summary",
			"GET /api/v1/admin/accounts/{accountId}",
			"PUT /api/v1/admin/accounts/{accountId}/state",
			"GET /api/v1/admin/audit-events",
			"GET /api/v1/admin/audit-events/export",
			"GET /api/v1/admin/product-journey-metrics",
			"GET /api/v1/admin/platform-reports/catalogue",
			"GET /api/v1/admin/platform-reports",
			"POST /api/v1/admin/platform-reports",
			"POST /api/v1/admin/platform-reports/{reportId}/retries",
			"GET /api/v1/admin/platform-reports/{reportId}/artifact",
			"GET /api/v1/admin/platform-report-schedules",
			"POST /api/v1/admin/platform-report-schedules",
			"PUT /api/v1/admin/platform-report-schedules/{scheduleId}",
			"DELETE /api/v1/admin/platform-report-schedules/{scheduleId}",
			"GET /api/v1/admin/retention/policies",
			"POST /api/v1/admin/retention/policies/{policyId}/sweep",
			"GET /api/v1/admin/retention/deletions",
			"POST /api/v1/admin/retention/deletions/{requestId}/retry",
			"POST /api/v1/admin/retention/deletions/{requestId}/holds",
			"DELETE /api/v1/admin/retention/deletions/{requestId}/holds");

	private static final Set<String> PLANNED_OPERATIONS = Set.of();
	private static final Set<String> PROTECTED_OPERATIONS = Set.of(
			"GET /internal/v1/accounts/{accountId}/authorization",
			"POST /internal/v1/community-chat/account-authorizations",
			"POST /api/v1/auth/logout",
			"POST /api/v1/auth/logout-all",
			"PUT /api/v1/account/password",
			"GET /api/v1/account",
			"GET /internal/v1/accounts/{accountId}/verified-email",
			"GET /api/v1/admin/accounts",
			"GET /api/v1/admin/accounts/summary",
			"GET /api/v1/admin/accounts/{accountId}",
			"PUT /api/v1/admin/accounts/{accountId}/state",
			"GET /api/v1/admin/audit-events",
			"GET /api/v1/admin/audit-events/export",
			"GET /api/v1/admin/product-journey-metrics",
			"GET /api/v1/admin/platform-reports/catalogue",
			"GET /api/v1/admin/platform-reports",
			"POST /api/v1/admin/platform-reports",
			"POST /api/v1/admin/platform-reports/{reportId}/retries",
			"GET /api/v1/admin/platform-reports/{reportId}/artifact",
			"GET /api/v1/admin/platform-report-schedules",
			"POST /api/v1/admin/platform-report-schedules",
			"PUT /api/v1/admin/platform-report-schedules/{scheduleId}",
			"DELETE /api/v1/admin/platform-report-schedules/{scheduleId}",
			"GET /api/v1/admin/retention/policies",
			"POST /api/v1/admin/retention/policies/{policyId}/sweep",
			"GET /api/v1/admin/retention/deletions",
			"POST /api/v1/admin/retention/deletions/{requestId}/retry",
			"POST /api/v1/admin/retention/deletions/{requestId}/holds",
			"DELETE /api/v1/admin/retention/deletions/{requestId}/holds");
	private static final Map<String, Set<String>> IMPLEMENTED_RESPONSES = Map.ofEntries(
			Map.entry("GET /internal/v1/accounts/{accountId}/authorization", Set.of("200", "401")),
			Map.entry("POST /internal/v1/community-chat/account-authorizations", Set.of("200", "400", "401")),
			Map.entry("POST /api/v1/auth/registrations", Set.of("201", "400", "409", "429")),
			Map.entry("POST /api/v1/auth/email-verifications", Set.of("200", "400", "429")),
			Map.entry("POST /api/v1/auth/email-verification-requests", Set.of("202", "400")),
			Map.entry("POST /api/v1/auth/login", Set.of("200", "400", "401", "429")),
			Map.entry("POST /api/v1/auth/google", Set.of("200", "400", "401", "403", "409", "503")),
			Map.entry("POST /api/v1/auth/refresh", Set.of("200", "400", "401", "409", "429")),
			Map.entry("POST /api/v1/auth/logout", Set.of("204", "400", "401")),
			Map.entry("POST /api/v1/auth/logout-all", Set.of("204", "401")),
			Map.entry("POST /api/v1/auth/password-recovery-requests", Set.of("202", "400")),
			Map.entry("POST /api/v1/auth/password-resets", Set.of("204", "400")),
			Map.entry("PUT /api/v1/account/password", Set.of("204", "400", "401")),
			Map.entry("GET /api/v1/account", Set.of("200", "401")),
			Map.entry("GET /internal/v1/notification-delivery-contacts/{accountId}", Set.of("200", "401", "404")),
			Map.entry("GET /internal/v1/accounts/{accountId}/verified-email", Set.of("200", "401", "404")),
			Map.entry("GET /api/v1/admin/accounts", Set.of("200", "400", "401", "403")),
			Map.entry("GET /api/v1/admin/accounts/summary", Set.of("200", "401", "403")),
			Map.entry("GET /api/v1/admin/accounts/{accountId}", Set.of("200", "400", "401", "403", "404")),
			Map.entry("PUT /api/v1/admin/accounts/{accountId}/state", Set.of("200", "400", "401", "403", "404", "409", "412")),
			Map.entry("GET /api/v1/admin/audit-events", Set.of("200", "400", "401", "403")),
			Map.entry("GET /api/v1/admin/audit-events/export", Set.of("200", "400", "401", "403")),
			Map.entry("GET /api/v1/admin/product-journey-metrics", Set.of("200", "400", "401", "403")),
			Map.entry("GET /api/v1/admin/platform-reports/catalogue", Set.of("200", "401", "403")),
			Map.entry("GET /api/v1/admin/platform-reports", Set.of("200", "400", "401", "403")),
			Map.entry("POST /api/v1/admin/platform-reports", Set.of("202", "400", "401", "403", "409")),
			Map.entry("POST /api/v1/admin/platform-reports/{reportId}/retries", Set.of("202", "400", "401", "403", "404", "409")),
			Map.entry("GET /api/v1/admin/platform-reports/{reportId}/artifact", Set.of("200", "401", "403", "404", "409", "410")),
			Map.entry("GET /api/v1/admin/platform-report-schedules", Set.of("200", "401", "403")),
			Map.entry("POST /api/v1/admin/platform-report-schedules", Set.of("201", "400", "401", "403", "409")),
			Map.entry("PUT /api/v1/admin/platform-report-schedules/{scheduleId}", Set.of("200", "400", "401", "403", "404", "412")),
			Map.entry("DELETE /api/v1/admin/platform-report-schedules/{scheduleId}", Set.of("204", "400", "401", "403", "404", "412")),
			Map.entry("GET /api/v1/admin/retention/policies", Set.of("200", "401", "403")),
			Map.entry("POST /api/v1/admin/retention/policies/{policyId}/sweep", Set.of("200", "401", "403", "404", "409", "422")),
			Map.entry("GET /api/v1/admin/retention/deletions", Set.of("200", "401", "403")),
			Map.entry("POST /api/v1/admin/retention/deletions/{requestId}/retry", Set.of("200", "401", "403", "404", "409", "422")),
			Map.entry("POST /api/v1/admin/retention/deletions/{requestId}/holds", Set.of("200", "400", "401", "403", "404")),
			Map.entry("DELETE /api/v1/admin/retention/deletions/{requestId}/holds", Set.of("200", "400", "401", "403", "404")));

	@Test
	void identityContractIsValidAndFullyResolved() {
		var contract = Path.of("..", "contracts", "openapi", "identity-service-v1.yaml").toAbsolutePath();
		var options = new ParseOptions();
		options.setResolve(true);
		options.setResolveFully(true);
		var result = new OpenAPIV3Parser().readLocation(contract.toUri().toString(), null, options);

		assertThat(result.getMessages()).isEmpty();
		assertThat(result.getOpenAPI()).isNotNull();
		assertThat(result.getOpenAPI().getPaths()).isNotEmpty();

		var implemented = new HashSet<String>();
		var planned = new HashSet<String>();
		result.getOpenAPI().getPaths().forEach((path, pathItem) -> {
			assertThat(pathItem.getExtensions())
					.as("contract status for %s", path)
					.containsKey("x-mentalbridge-status");
			var status = pathItem.getExtensions().get("x-mentalbridge-status");
			assertThat(status).isIn("implemented", "planned");
			pathItem.readOperationsMap().forEach((method, operation) -> {
				var key = method.name() + " " + path;
				if ("implemented".equals(status)) {
					implemented.add(key);
					assertThat(operation.getResponses().keySet())
							.as("documented responses for %s", key)
							.isEqualTo(IMPLEMENTED_RESPONSES.get(key));
					var protectedOperation = operation.getSecurity() != null && !operation.getSecurity().isEmpty();
					assertThat(protectedOperation)
							.as("authentication requirement for %s", key)
							.isEqualTo(PROTECTED_OPERATIONS.contains(key));
				} else {
					planned.add(key);
				}
			});
		});

		assertThat(implemented).isEqualTo(IMPLEMENTED_OPERATIONS);
		assertThat(planned).isEqualTo(PLANNED_OPERATIONS);
		var summaryRoles = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("AccountSummary")
				.getProperties().get("roles");
		var detailRoles = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("AccountDetail")
				.getProperties().get("roles");
		var registrationActor = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("RegistrationRequest")
				.getProperties().get("actorType");
		var deletionHoldReason = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("DeletionHoldReason");
		var deletionEvidenceReference = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("DeletionOwnerFact")
				.getProperties().get("evidenceReference");
		var retentionJobStatusSource = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("RetentionPolicy")
				.getProperties().get("jobStatusSource");
		var retentionJobStatus = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("RetentionPolicy")
				.getProperties().get("jobStatus");
		var manualHoldSupported = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("RetentionPolicy")
				.getProperties().get("manualHoldSupported");
		var manualEscalationRequired = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("RetentionPolicy")
				.getProperties().get("manualEscalationRequired");
		assertThat(summaryRoles.getMaxItems()).isEqualTo(1);
		assertThat(detailRoles.getMaxItems()).isEqualTo(1);
		assertThat(registrationActor.getEnum()).extracting(Object::toString).containsExactly("USER", "SPECIALIST");
		var googleRequest = result.getOpenAPI().getComponents().getSchemas().get("GoogleSignInRequest");
		var googleActor = (Schema<?>) googleRequest.getProperties().get("actorType");
		assertThat(googleActor.getEnum()).extracting(Object::toString).containsExactly("USER", "SPECIALIST");
		assertThat(googleRequest.getRequired()).doesNotContain("actorType");
		assertThat(retentionJobStatusSource.getEnum()).extracting(Object::toString).containsExactly(
				"IDENTITY_POLICY_CATALOG", "IDENTITY_EXECUTION_RECORD", "NO_AUTHORITATIVE_SIGNAL");
		assertThat(retentionJobStatus.getDescription()).contains("does not by itself mean retries are exhausted");
		assertThat(manualHoldSupported.getDescription()).contains("owner-level", "Identity coordinator Hold");
		assertThat(manualEscalationRequired).isNotNull();
		assertThat(manualEscalationRequired.getDescription()).contains("three consecutive failed or stale executions");
		assertThat(deletionHoldReason.getEnum()).extracting(Object::toString).containsExactly(
				"STATUTORY_INQUIRY",
				"PENDING_DISPUTE",
				"ACTIVE_SAFETY_REVIEW",
				"SCHEDULED_APPOINTMENT_ACTIVE",
				"USER_CONTESTED",
				"AUDIT_COMPLIANCE_HOLD");
		assertThat(deletionEvidenceReference.getPattern()).isEqualTo(
				"^audit:identity:account-deleted:[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
		assertThat(deletionEvidenceReference.getMaxLength()).isEqualTo(67);
		assertThat(deletionEvidenceReference.getDescription())
				.contains("committed authoritative Identity audit event");
		var retentionFailureCode = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("RetentionFailureCode");
		assertThat(retentionFailureCode.getEnum()).extracting(Object::toString).containsExactly(
				"PRIOR_EXECUTION_STALE", "SWEEP_EXECUTION_FAILED");
		assertThat(result.getOpenAPI().getComponents().getSchemas().get("AuditDomain").getEnum())
				.extracting(Object::toString).contains("DATA_RETENTION")
				.containsExactlyInAnyOrder(names(AdministrationAuditService.AuditDomain.values()));
		assertThat(result.getOpenAPI().getComponents().getSchemas().get("AuditSourceService").getEnum())
				.extracting(Object::toString).contains(names(RetentionOwnerService.values()))
				.containsExactlyInAnyOrder(names(AdministrationAuditService.AuditSourceService.values()));
		var deletionFailureReason = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("DeletionFailureReason");
		assertThat(deletionFailureReason.getEnum()).extracting(Object::toString).containsExactly(
				"ACCOUNT_NOT_FOUND");
		var deletionFailureCode = (Schema<?>) result.getOpenAPI().getComponents().getSchemas().get("DeletionFailureCode");
		assertThat(deletionFailureCode.getEnum()).extracting(Object::toString).containsExactly(
				"ACCOUNT_NOT_FOUND", "RETRY_LIMIT_EXHAUSTED");
	}

	private static String[] names(Enum<?>[] values) {
		return Arrays.stream(values).map(Enum::name).toArray(String[]::new);
	}

}
