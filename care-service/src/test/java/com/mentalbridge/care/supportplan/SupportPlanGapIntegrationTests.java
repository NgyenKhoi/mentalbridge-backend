package com.mentalbridge.care.supportplan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.care.CareTestProperties;
import com.mentalbridge.care.TestcontainersConfiguration;
import com.mentalbridge.care.entitlement.CurrentEntitlementResponse;
import com.mentalbridge.care.entitlement.CurrentEntitlementResponse.EntitlementSource;
import com.mentalbridge.care.entitlement.CurrentEntitlementResponse.ServicePackage;
import com.mentalbridge.care.entitlement.EntitlementClient;
import com.mentalbridge.care.resourceeligibility.ResourceEligibilityClient;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.EligibilityRole;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceCategory;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceEligibilityBatchRequest;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceEligibilityBatchResponse;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceEligibilityOutcome;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceEligibilityReasonCode;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceEligibilityResult;
import com.mentalbridge.care.supportplan.ConsultationResourceProposalHttpClient.ResourceProposal;

/** MB-1541: Report5 UTCIDs for MB-042 to MB-055 (legacy v1 SupportPlan, occurrences, plan change requests). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class SupportPlanGapIntegrationTests extends CareTestProperties {

	private static final UUID PHQ9_DEFINITION = UUID.fromString("10000000-0000-0000-0000-000000000004");
	private static final UUID GAD7_DEFINITION = UUID.fromString("10000000-0000-0000-0000-000000000003");
	private static final String PROPOSED_RESOURCE = "00000000-0000-4000-8000-000000000205";

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired ObjectMapper objectMapper;
	@MockitoBean EntitlementClient entitlements;
	@MockitoBean ResourceEligibilityClient eligibility;
	@MockitoBean ConsultationResourceProposalClient resourceProposals;

	@BeforeEach
	void dependencies() {
		when(entitlements.current(any(), anyString(), any()))
				.thenAnswer(invocation -> entitlement(invocation.getArgument(0), ServicePackage.PLUS));
		doAnswer(invocation -> {
			var request = (ResourceEligibilityBatchRequest) invocation.getArgument(0);
			var results = request.requests().stream().map(query -> new ResourceEligibilityResult(query.requestId(),
					query.resourceId(), query.contentVersion(), ResourceEligibilityOutcome.ELIGIBLE,
					ResourceEligibilityReasonCode.ELIGIBLE_MATCH,
					query.requiredRole().name().equals("PRIMARY") ? EligibilityRole.PRIMARY : EligibilityRole.ADJUNCT,
					UUID.randomUUID().toString(), ResourceCategory.ARTICLE, "Tài nguyên hỗ trợ đã duyệt",
					"Nội dung sức khỏe tổng quát đã được rà soát.", null)).toList();
			return new ResourceEligibilityBatchResponse("content-eligibility-v1", "2026-09-19T00:00:00Z", results);
		}).when(eligibility).resolve(any(), anyString(), any());
		doAnswer(call -> call.<List<String>>getArgument(0).stream()
				.collect(java.util.stream.Collectors.toMap(id -> id, id -> id.endsWith("0201") ? "1" : "0")))
				.when(eligibility).currentVersions(org.mockito.ArgumentMatchers.anyList(), anyString(), any());
	}

	// MB-042 Propose Plan Draft

	@Test
	void mb042Utcid02PremiumUserGetsOneReplayableLegacyDraft() throws Exception {
		var userId = insertProfile();
		when(entitlements.current(any(), anyString(), any()))
				.thenAnswer(invocation -> entitlement(invocation.getArgument(0), ServicePackage.PREMIUM));
		var evaluationId = evaluation(userId, "MILD", "MILD");

		var created = mvc.perform(post("/api/v1/support-plans").with(user(userId))
				.header("Idempotency-Key", "support-plan-gap-premium-01")
				.contentType(MediaType.APPLICATION_JSON).content(body(evaluationId)))
				.andExpect(status().isCreated()).andExpect(header().string("ETag", "\"0\""))
				.andExpect(jsonPath("$.status").value("DRAFT"))
				.andExpect(jsonPath("$.entitlement.packageCode").value("PREMIUM"))
				.andReturn().getResponse().getContentAsString();
		var replayed = mvc.perform(post("/api/v1/support-plans").with(user(userId))
				.header("Idempotency-Key", "support-plan-gap-premium-01")
				.contentType(MediaType.APPLICATION_JSON).content(body(evaluationId)))
				.andExpect(status().isCreated())
				.andReturn().getResponse().getContentAsString();

		assertThat(objectMapper.readTree(replayed)).isEqualTo(objectMapper.readTree(created));
		assertThat(countPlans(userId, "DRAFT")).isEqualTo(1);
		assertThat(countPlans(userId, "ACTIVE")).isZero();
	}

	// MB-043 View Current Plan Draft

	@Test
	void mb043Utcid04CurrentDraftWithoutBearerTokenIsUnauthenticated() throws Exception {
		mvc.perform(get("/api/v1/support-plans/current-draft"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
				.andExpect(jsonPath("$.title").value("Authentication is required"));
	}

	// MB-044 Replace Resource Choices

	@Test
	void mb044Utcid03StaleIfMatchLeavesChoicesAndVersionUnchanged() throws Exception {
		var userId = insertProfile();
		var draft = createPlan(userId, evaluation(userId, "MINIMAL", "MINIMAL"), "support-plan-gap-choice-stale");
		var planId = planId(draft);

		mvc.perform(put("/api/v1/support-plans/{id}/choices", planId).with(user(userId))
				.header("If-Match", "\"5\"").contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsBytes(firstSlotChoice(draft))))
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_VERSION_MISMATCH"))
				.andExpect(jsonPath("$.detail").value("SupportPlan version does not match If-Match"));

		var reloaded = mvc.perform(get("/api/v1/support-plans/current-draft").with(user(userId)))
				.andExpect(status().isOk()).andExpect(header().string("ETag", "\"0\""))
				.andReturn().getResponse().getContentAsString();
		assertThat(objectMapper.readTree(reloaded)).isEqualTo(draft);
	}

	@Test
	void mb044Utcid05ChoicesOnANonDraftPlanConflict() throws Exception {
		var userId = insertProfile();
		var draft = createPlan(userId, evaluation(userId, "MINIMAL", "MINIMAL"), "support-plan-gap-choice-active");
		var planId = planId(draft);
		activate(userId, planId, "support-plan-gap-choice-activate");

		mvc.perform(put("/api/v1/support-plans/{id}/choices", planId).with(user(userId))
				.header("If-Match", "\"1\"").contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsBytes(firstSlotChoice(draft))))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_NOT_DRAFT"))
				.andExpect(jsonPath("$.detail").value("Only a SupportPlan draft accepts this command"));
	}

	@Test
	void mb044Utcid06EmptySlotSelectionsFailValidation() throws Exception {
		var userId = insertProfile();
		var draft = createPlan(userId, evaluation(userId, "MINIMAL", "MINIMAL"), "support-plan-gap-choice-empty");

		mvc.perform(put("/api/v1/support-plans/{id}/choices", planId(draft)).with(user(userId))
				.header("If-Match", "\"0\"").contentType(MediaType.APPLICATION_JSON)
				.content("{\"slotSelections\":[]}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.title").value("Request validation failed"));
		assertThat(jdbc.sql("select version from support_plan where id=:id").param("id", planId(draft))
				.query(Long.class).single()).isZero();
	}

	// MB-045 Activate Plan

	@Test
	void mb045Utcid05ReusedActivationKeyWithADifferentCommandConflicts() throws Exception {
		var userId = insertProfile();
		var planId = planId(createPlan(userId, evaluation(userId, "MINIMAL", "MINIMAL"),
				"support-plan-gap-activate-create"));
		activate(userId, planId, "support-plan-gap-activate-key");

		mvc.perform(post("/api/v1/support-plans/{id}/activate", planId).with(user(userId))
				.header("If-Match", "\"1\"").header("Idempotency-Key", "support-plan-gap-activate-key"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"))
				.andExpect(jsonPath("$.detail")
						.value("Idempotency-Key was already used with a different SupportPlan command"));
		assertThat(jdbc.sql("select version from support_plan where id=:id").param("id", planId)
				.query(Long.class).single()).isEqualTo(1);
	}

	// MB-046 View Active Plan

	@Test
	void mb046Utcid02PausedPlanRemainsCurrentWithoutSideEffects() throws Exception {
		var userId = insertProfile();
		var planId = activePlan(userId, "support-plan-gap-current-paused");
		changeStatus(userId, planId, 1, "{\"status\":\"PAUSED\"}").andExpect(status().isOk());

		var first = mvc.perform(get("/api/v1/support-plans/current").with(user(userId)))
				.andExpect(status().isOk()).andExpect(header().string("ETag", "\"2\""))
				.andExpect(jsonPath("$.supportPlanId").value(planId.toString()))
				.andExpect(jsonPath("$.status").value("PAUSED"))
				.andReturn().getResponse().getContentAsString();
		var second = mvc.perform(get("/api/v1/support-plans/current").with(user(userId)))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

		assertThat(objectMapper.readTree(second)).isEqualTo(objectMapper.readTree(first));
		assertThat(jdbc.sql("select count(*) from support_plan where user_id=:id").param("id", userId)
				.query(Long.class).single()).isEqualTo(1);
		assertThat(jdbc.sql("select version from support_plan where id=:id").param("id", planId)
				.query(Long.class).single()).isEqualTo(2);
	}

	@Test
	void mb046Utcid05CurrentPlanWithoutBearerTokenIsUnauthenticated() throws Exception {
		mvc.perform(get("/api/v1/support-plans/current"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
	}

	// MB-047 Track Plan Activities

	@Test
	void mb047Utcid02PausedPlanListsPersistedOccurrencesWithoutFabricatingCompletion() throws Exception {
		var userId = insertProfile();
		var planId = activePlan(userId, "support-plan-gap-list-paused");
		changeStatus(userId, planId, 1, "{\"status\":\"PAUSED\"}").andExpect(status().isOk());
		var bounds = jdbc.sql("""
				select min(local_date) as from_date, max(local_date) as through_date
				from support_plan_activity_occurrence where user_id = :id
				""").param("id", userId).query((row, index) -> List.of(
				row.getObject("from_date", LocalDate.class), row.getObject("through_date", LocalDate.class))).single();
		long rows = countOccurrences(userId);
		String path = "/api/v1/support-plan-occurrences?from=" + bounds.get(0) + "&through=" + bounds.get(1);

		var first = mvc.perform(get(path).with(user(userId))).andExpect(status().isOk())
				.andExpect(jsonPath("$.supportPlanId").value(planId.toString()))
				.andExpect(jsonPath("$.supportPlanStatus").value("PAUSED"))
				.andReturn().getResponse().getContentAsString();
		var repeated = mvc.perform(get(path).with(user(userId))).andExpect(status().isOk())
				.andReturn().getResponse().getContentAsString();

		assertThat(objectMapper.readTree(repeated)).isEqualTo(objectMapper.readTree(first));
		var occurrences = objectMapper.readTree(first).path("occurrences");
		assertThat(occurrences.size()).isPositive();
		occurrences.forEach(occurrence -> assertThat(occurrence.path("state").asText()).isNotEqualTo("COMPLETED"));
		assertThat(countOccurrences(userId)).isEqualTo(rows);
	}

	@Test
	void mb047Utcid03NoCurrentPlanReturnsNotFound() throws Exception {
		LocalDate today = today();
		mvc.perform(get("/api/v1/support-plan-occurrences?from=" + today + "&through=" + today)
				.with(user(insertProfile())))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_CURRENT_NOT_FOUND"))
				.andExpect(jsonPath("$.detail").value("Current SupportPlan was not found"));
	}

	@Test
	void mb047Utcid04FromAfterThroughIsRejected() throws Exception {
		var userId = insertProfile();
		activePlan(userId, "support-plan-gap-window-order");
		LocalDate today = today();

		mvc.perform(get("/api/v1/support-plan-occurrences?from=" + today.plusDays(1) + "&through=" + today)
				.with(user(userId)))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("OCCURRENCE_WINDOW_INVALID"))
				.andExpect(jsonPath("$.detail")
						.value("Occurrence window must be an inclusive range of at most 31 local days"));
	}

	@Test
	void mb047Utcid05WindowLongerThanThirtyOneDaysIsRejected() throws Exception {
		var userId = insertProfile();
		activePlan(userId, "support-plan-gap-window-long");
		LocalDate today = today();

		mvc.perform(get("/api/v1/support-plan-occurrences?from=" + today + "&through=" + today.plusDays(31))
				.with(user(userId)))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("OCCURRENCE_WINDOW_INVALID"))
				.andExpect(jsonPath("$.detail")
						.value("Occurrence window must be an inclusive range of at most 31 local days"));
	}

	@Test
	void mb047Utcid06WindowOutsideSupportedRangeIsRejected() throws Exception {
		var userId = insertProfile();
		activePlan(userId, "support-plan-gap-window-range");
		LocalDate today = today();

		mvc.perform(get("/api/v1/support-plan-occurrences?from=" + today.minusDays(60)
				+ "&through=" + today.minusDays(58)).with(user(userId)))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("OCCURRENCE_WINDOW_INVALID"))
				.andExpect(jsonPath("$.detail")
						.value("Occurrence window is outside the supported today and upcoming range"));
	}

	// MB-048 Record Activity Completion

	@Test
	void mb048Utcid04InvalidTargetStateFailsValidation() throws Exception {
		var userId = insertProfile();
		activePlan(userId, "support-plan-gap-state-invalid");
		var occurrenceId = firstOccurrence(userId);

		mvc.perform(put("/api/v1/support-plan-occurrences/{id}/state", occurrenceId).with(user(userId))
				.header("If-Match", "\"0\"").contentType(MediaType.APPLICATION_JSON)
				.content("{\"state\":\"CANCELLED\"}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
		assertThat(jdbc.sql("select state from support_plan_activity_occurrence where id=:id")
				.param("id", occurrenceId).query(String.class).single()).isEqualTo("SCHEDULED");
	}

	@Test
	void mb048Utcid05UnknownOrForeignOccurrenceReturnsNotFound() throws Exception {
		var owner = insertProfile();
		activePlan(owner, "support-plan-gap-state-foreign");
		var foreignOccurrence = firstOccurrence(owner);
		var other = insertProfile();

		for (var occurrenceId : List.of(UUID.randomUUID(), foreignOccurrence)) {
			mvc.perform(put("/api/v1/support-plan-occurrences/{id}/state", occurrenceId).with(user(other))
					.header("If-Match", "\"0\"").contentType(MediaType.APPLICATION_JSON)
					.content("{\"state\":\"COMPLETED\"}"))
					.andExpect(status().isNotFound())
					.andExpect(jsonPath("$.code").value("OCCURRENCE_NOT_FOUND"))
					.andExpect(jsonPath("$.detail").value("SupportPlan occurrence was not found"));
		}
	}

	@Test
	void mb048Utcid06OccurrenceOfANoLongerCurrentPlanConflicts() throws Exception {
		var userId = insertProfile();
		var planId = activePlan(userId, "support-plan-gap-state-ended");
		var occurrenceId = firstOccurrence(userId);
		changeStatus(userId, planId, 1, "{\"status\":\"COMPLETED\",\"completionReason\":\"USER_DECISION\"}")
				.andExpect(status().isOk());

		mvc.perform(put("/api/v1/support-plan-occurrences/{id}/state", occurrenceId).with(user(userId))
				.header("If-Match", "\"0\"").contentType(MediaType.APPLICATION_JSON)
				.content("{\"state\":\"COMPLETED\"}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_NOT_ACTIVE"));
	}

	// MB-049 Record Activity Helpfulness

	@Test
	void mb049Utcid02HelpfulnessUpdatesTheSameCompletedOccurrenceAndKeepsItsSource() throws Exception {
		var userId = insertProfile();
		activePlan(userId, "support-plan-gap-helpful");
		var occurrenceId = firstOccurrence(userId);
		var completed = objectMapper.readTree(mvc.perform(put("/api/v1/support-plan-occurrences/{id}/state",
				occurrenceId).with(user(userId)).header("If-Match", "\"0\"")
				.contentType(MediaType.APPLICATION_JSON).content("{\"state\":\"COMPLETED\"}"))
				.andExpect(status().isOk()).andExpect(header().string("ETag", "\"1\""))
				.andReturn().getResponse().getContentAsString());

		var updated = objectMapper.readTree(mvc.perform(put("/api/v1/support-plan-occurrences/{id}/engagement",
				occurrenceId).with(user(userId)).header("If-Match", "\"1\"")
				.contentType(MediaType.APPLICATION_JSON)
				.content("""
						{"state":"COMPLETED","hidden":false,"helpfulness":"HELPFUL","barrierCode":null,
						 "reflection":null,"summaryReuseApproved":false}
						"""))
				.andExpect(status().isOk()).andExpect(header().string("ETag", "\"2\""))
				.andExpect(jsonPath("$.occurrenceId").value(occurrenceId.toString()))
				.andExpect(jsonPath("$.state").value("COMPLETED"))
				.andExpect(jsonPath("$.helpfulness").value("HELPFUL"))
				.andReturn().getResponse().getContentAsString());

		assertThat(updated.path("source")).isEqualTo(completed.path("source"));
		assertThat(jdbc.sql("select count(*) from support_plan_activity_occurrence where id=:id")
				.param("id", occurrenceId).query(Long.class).single()).isEqualTo(1);
	}

	@Test
	void mb049Utcid03HelpfulnessOutsideTheAllowedValuesFailsValidation() throws Exception {
		var userId = insertProfile();
		activePlan(userId, "support-plan-gap-helpful-bad");
		var occurrenceId = firstOccurrence(userId);

		mvc.perform(put("/api/v1/support-plan-occurrences/{id}/engagement", occurrenceId).with(user(userId))
				.header("If-Match", "\"0\"").contentType(MediaType.APPLICATION_JSON)
				.content("""
						{"state":"COMPLETED","hidden":false,"helpfulness":"EXTREMELY_HELPFUL","barrierCode":null,
						 "reflection":null,"summaryReuseApproved":false}
						"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.title").value("Request validation failed"));
		assertThat(jdbc.sql("select version from support_plan_activity_occurrence where id=:id")
				.param("id", occurrenceId).query(Long.class).single()).isZero();
	}

	// MB-050 Pause Plan

	@Test
	void mb050Utcid04PauseWithStaleIfMatchFails() throws Exception {
		var userId = insertProfile();
		var planId = activePlan(userId, "support-plan-gap-pause-stale");

		changeStatus(userId, planId, 0, "{\"status\":\"PAUSED\"}")
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_VERSION_MISMATCH"))
				.andExpect(jsonPath("$.detail").value("SupportPlan version does not match If-Match"));
		assertThat(planStatus(planId)).isEqualTo("ACTIVE");
	}

	@Test
	void mb050Utcid06PauseUnknownOrForeignPlanReturnsNotFound() throws Exception {
		var owner = insertProfile();
		var foreignPlan = activePlan(owner, "support-plan-gap-pause-foreign");
		var other = insertProfile();

		for (var planId : List.of(UUID.randomUUID(), foreignPlan)) {
			changeStatus(other, planId, 1, "{\"status\":\"PAUSED\"}")
					.andExpect(status().isNotFound())
					.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_NOT_FOUND"))
					.andExpect(jsonPath("$.detail").value("SupportPlan was not found"));
		}
		assertThat(planStatus(foreignPlan)).isEqualTo("ACTIVE");
	}

	// MB-051 Resume Plan

	@Test
	void mb051Utcid02ResumeOfAnAlreadyActivePlanIsANoOpReplay() throws Exception {
		var userId = insertProfile();
		var planId = activePlan(userId, "support-plan-gap-resume-replay");
		long occurrences = countOccurrences(userId);

		changeStatus(userId, planId, 1, "{\"status\":\"ACTIVE\"}")
				.andExpect(status().isOk()).andExpect(header().string("ETag", "\"1\""))
				.andExpect(jsonPath("$.status").value("ACTIVE"));
		assertThat(jdbc.sql("select version from support_plan where id=:id").param("id", planId)
				.query(Long.class).single()).isEqualTo(1);
		assertThat(countOccurrences(userId)).isEqualTo(occurrences);
	}

	@Test
	void mb051Utcid03ResumeOfADraftIsAnInvalidTransition() throws Exception {
		var userId = insertProfile();
		var planId = planId(createPlan(userId, evaluation(userId, "MINIMAL", "MINIMAL"),
				"support-plan-gap-resume-draft"));

		changeStatus(userId, planId, 0, "{\"status\":\"ACTIVE\"}")
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_TRANSITION_INVALID"));
		assertThat(planStatus(planId)).isEqualTo("DRAFT");
	}

	@Test
	void mb051Utcid04ResumeWithStaleIfMatchFails() throws Exception {
		var userId = insertProfile();
		var planId = activePlan(userId, "support-plan-gap-resume-stale");
		changeStatus(userId, planId, 1, "{\"status\":\"PAUSED\"}").andExpect(status().isOk());

		changeStatus(userId, planId, 1, "{\"status\":\"ACTIVE\"}")
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_VERSION_MISMATCH"));
		assertThat(planStatus(planId)).isEqualTo("PAUSED");
	}

	@Test
	void mb051Utcid05ResumeWithCompletionReasonIsRejected() throws Exception {
		var userId = insertProfile();
		var planId = activePlan(userId, "support-plan-gap-resume-reason");
		changeStatus(userId, planId, 1, "{\"status\":\"PAUSED\"}").andExpect(status().isOk());

		changeStatus(userId, planId, 2, "{\"status\":\"ACTIVE\",\"completionReason\":\"OTHER\"}")
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_COMPLETION_REASON_INVALID"))
				.andExpect(jsonPath("$.detail").value("Completion reason is accepted only when completing a SupportPlan"));
		assertThat(planStatus(planId)).isEqualTo("PAUSED");
	}

	@Test
	void mb051Utcid06ResumeUnknownOrForeignPlanReturnsNotFound() throws Exception {
		var owner = insertProfile();
		var foreignPlan = activePlan(owner, "support-plan-gap-resume-foreign");
		changeStatus(owner, foreignPlan, 1, "{\"status\":\"PAUSED\"}").andExpect(status().isOk());
		var other = insertProfile();

		for (var planId : List.of(UUID.randomUUID(), foreignPlan)) {
			changeStatus(other, planId, 2, "{\"status\":\"ACTIVE\"}")
					.andExpect(status().isNotFound())
					.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_NOT_FOUND"));
		}
		assertThat(planStatus(foreignPlan)).isEqualTo("PAUSED");
	}

	// MB-052 Complete Plan

	@Test
	void mb052Utcid02OwnerCompletesAPausedPlanWithAReason() throws Exception {
		var userId = insertProfile();
		var planId = activePlan(userId, "support-plan-gap-complete-paused");
		changeStatus(userId, planId, 1, "{\"status\":\"PAUSED\"}").andExpect(status().isOk());

		changeStatus(userId, planId, 2, "{\"status\":\"COMPLETED\",\"completionReason\":\"USER_DECISION\"}")
				.andExpect(status().isOk()).andExpect(header().string("ETag", "\"3\""))
				.andExpect(jsonPath("$.status").value("COMPLETED"))
				.andExpect(jsonPath("$.completionReason").value("USER_DECISION"))
				.andExpect(jsonPath("$.completedAt").isString());
		mvc.perform(get("/api/v1/support-plans/current").with(user(userId))).andExpect(status().isNotFound());
	}

	@Test
	void mb052Utcid04CompletingADraftIsAnInvalidTransition() throws Exception {
		var userId = insertProfile();
		var planId = planId(createPlan(userId, evaluation(userId, "MINIMAL", "MINIMAL"),
				"support-plan-gap-complete-draft"));

		changeStatus(userId, planId, 0, "{\"status\":\"COMPLETED\"}")
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_TRANSITION_INVALID"));
		assertThat(planStatus(planId)).isEqualTo("DRAFT");
	}

	@Test
	void mb052Utcid05CompleteWithStaleIfMatchFails() throws Exception {
		var userId = insertProfile();
		var planId = activePlan(userId, "support-plan-gap-complete-stale");

		changeStatus(userId, planId, 0, "{\"status\":\"COMPLETED\"}")
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_VERSION_MISMATCH"));
		assertThat(planStatus(planId)).isEqualTo("ACTIVE");
	}

	// MB-053 Replace Plan

	@Test
	void mb053Utcid05ReplacingAPlanThatIsNoLongerCurrentIsAnInvalidTransition() throws Exception {
		var userId = insertProfile();
		var completedId = activePlan(userId, "support-plan-gap-replace-ended");
		changeStatus(userId, completedId, 1, "{\"status\":\"COMPLETED\"}").andExpect(status().isOk());
		var draftId = planId(createPlan(userId, evaluation(userId, "MILD", "MINIMAL"),
				"support-plan-gap-replace-draft"));

		mvc.perform(post("/api/v1/support-plans/{id}/replace", draftId).with(user(userId))
				.header("If-Match", "\"0\"").header("Idempotency-Key", "support-plan-gap-replace-ended-cmd")
				.contentType(MediaType.APPLICATION_JSON).content(replacementBody(completedId, 2, UUID.randomUUID())))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_TRANSITION_INVALID"));
		assertThat(planStatus(completedId)).isEqualTo("COMPLETED");
		assertThat(planStatus(draftId)).isEqualTo("DRAFT");
	}

	@Test
	void mb053Utcid06FreeEntitlementCannotReplaceTheCurrentPlan() throws Exception {
		var userId = insertProfile();
		var currentId = activePlan(userId, "support-plan-gap-replace-free");
		var draftId = planId(createPlan(userId, evaluation(userId, "MILD", "MINIMAL"),
				"support-plan-gap-replace-free-draft"));
		var summaryId = insertReassessmentSummary(userId);
		when(entitlements.current(any(), anyString(), any()))
				.thenAnswer(invocation -> entitlement(invocation.getArgument(0), ServicePackage.FREE));

		mvc.perform(post("/api/v1/support-plans/{id}/replace", draftId).with(user(userId))
				.header("If-Match", "\"0\"").header("Idempotency-Key", "support-plan-gap-replace-free-cmd")
				.contentType(MediaType.APPLICATION_JSON).content(replacementBody(currentId, 1, summaryId)))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("SUPPORT_PLAN_ENTITLEMENT_REQUIRED"))
				.andExpect(jsonPath("$.detail").value("A current PLUS or PREMIUM entitlement is required for SupportPlan"));
		assertThat(planStatus(currentId)).isEqualTo("ACTIVE");
		assertThat(planStatus(draftId)).isEqualTo("DRAFT");
	}

	// MB-054 Review Plan Change Request

	@Test
	void mb054Utcid01UserRetrievesThePendingRequestByItsProposal() throws Exception {
		var userId = insertProfile();
		var change = planChangeRequest(userId, "plan-change-gap-read-01");

		mvc.perform(get("/api/v1/plan-change-requests/by-proposal/{id}", change.proposalId()).with(user(userId)))
				.andExpect(status().isOk()).andExpect(header().string("ETag", "\"0\""))
				.andExpect(jsonPath("$.requestId").value(change.requestId().toString()))
				.andExpect(jsonPath("$.sourceProposalId").value(change.proposalId().toString()))
				.andExpect(jsonPath("$.status").value("READY_FOR_REVIEW"))
				.andExpect(jsonPath("$.decidedAt").doesNotExist());
	}

	@Test
	void mb054Utcid02RequestDetailsAreBoundedAndDoNotMutateThePlan() throws Exception {
		var userId = insertProfile();
		var change = planChangeRequest(userId, "plan-change-gap-read-02");

		mvc.perform(get("/api/v1/plan-change-requests/by-proposal/{id}", change.proposalId()).with(user(userId)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.proposedResource.resourceId").value(PROPOSED_RESOURCE))
				.andExpect(jsonPath("$.proposedResource.resourceVersion").value("1"))
				.andExpect(jsonPath("$.targetSlotId").isString())
				.andExpect(jsonPath("$.currentSupportPlanId").value(change.planId().toString()))
				.andExpect(jsonPath("$.currentSupportPlanVersion").value(1))
				.andExpect(jsonPath("$.replacementSupportPlanId").doesNotExist());
		assertThat(planStatus(change.planId())).isEqualTo("ACTIVE");
		assertThat(jdbc.sql("select version from support_plan where id=:id").param("id", change.planId())
				.query(Long.class).single()).isEqualTo(1);
		assertThat(jdbc.sql("select count(*) from support_plan where user_id=:id").param("id", userId)
				.query(Long.class).single()).isEqualTo(1);
	}

	@Test
	void mb054Utcid03UnknownProposalReturnsNotFound() throws Exception {
		mvc.perform(get("/api/v1/plan-change-requests/by-proposal/{id}", UUID.randomUUID())
				.with(user(insertProfile())))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("PLAN_CHANGE_REQUEST_NOT_FOUND"));
	}

	@Test
	void mb054Utcid04AnotherUsersRequestIsNotDisclosed() throws Exception {
		var owner = insertProfile();
		var change = planChangeRequest(owner, "plan-change-gap-read-04");

		mvc.perform(get("/api/v1/plan-change-requests/by-proposal/{id}", change.proposalId())
				.with(user(insertProfile())))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("PLAN_CHANGE_REQUEST_NOT_FOUND"));
	}

	// MB-055 Decide Plan Change Request

	@Test
	void mb055Utcid03DecidingAnAlreadyResolvedRequestConflicts() throws Exception {
		var userId = insertProfile();
		var change = planChangeRequest(userId, "plan-change-gap-decide-03");
		decide(userId, change.requestId(), 0, "plan-change-gap-reject-03", "REJECT")
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REJECTED"));

		decide(userId, change.requestId(), 1, "plan-change-gap-accept-03", "ACCEPT")
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
		assertThat(jdbc.sql("select status from plan_change_request where id=:id").param("id", change.requestId())
				.query(String.class).single()).isEqualTo("REJECTED");
		assertThat(planStatus(change.planId())).isEqualTo("ACTIVE");
	}

	@Test
	void mb055Utcid04DecisionWithStaleRequestVersionFails() throws Exception {
		var userId = insertProfile();
		var change = planChangeRequest(userId, "plan-change-gap-decide-04");

		decide(userId, change.requestId(), 3, "plan-change-gap-stale-04", "REJECT")
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("PLAN_CHANGE_REQUEST_VERSION_MISMATCH"));
		assertThat(jdbc.sql("select status from plan_change_request where id=:id").param("id", change.requestId())
				.query(String.class).single()).isEqualTo("READY_FOR_REVIEW");
	}

	@Test
	void mb055Utcid05UnknownRequestReturnsNotFound() throws Exception {
		decide(insertProfile(), UUID.randomUUID(), 0, "plan-change-gap-unknown-05", "REJECT")
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("PLAN_CHANGE_REQUEST_NOT_FOUND"));
	}

	private record ChangeRequest(UUID planId, UUID proposalId, UUID requestId) { }

	private ChangeRequest planChangeRequest(UUID userId, String key) throws Exception {
		mvc.perform(put("/api/v2/support-plan-personalization").with(user(userId))
				.header("If-Match", "\"0\"").contentType(MediaType.APPLICATION_JSON)
				.content("""
						{"preferredFocus":"MOTIVATION","preferredDaypart":"EVENING",
						 "preferredActivityModes":[],"commonBarriers":[]}
						"""))
				.andExpect(status().isOk());
		var planId = activePlan(userId, key + "-plan");
		var proposalId = UUID.randomUUID();
		when(resourceProposals.get(eq(proposalId), anyString(), any())).thenReturn(new ResourceProposal(proposalId, 1,
				UUID.randomUUID(), userId, UUID.randomUUID(), UUID.randomUUID(), 1, UUID.randomUUID(),
				UUID.fromString(PROPOSED_RESOURCE), "1", "TRY_ALTERNATIVE_RESOURCE", "Tài nguyên hỗ trợ được đề xuất",
				"Đề xuất sau nội dung đã trao đổi.", "session-summary-v1", Instant.parse("2026-10-02T02:00:00Z")));
		var created = mvc.perform(post("/api/v1/plan-change-requests").with(user(userId))
				.header("Idempotency-Key", key + "-create").contentType(MediaType.APPLICATION_JSON)
				.content("{\"proposalId\":\"" + proposalId + "\"}"))
				.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		return new ChangeRequest(planId, proposalId,
				UUID.fromString(objectMapper.readTree(created).path("requestId").asText()));
	}

	private org.springframework.test.web.servlet.ResultActions decide(UUID userId, UUID requestId, long version,
			String key, String decision) throws Exception {
		return mvc.perform(put("/api/v1/plan-change-requests/{id}/decision", requestId).with(user(userId))
				.header("If-Match", "\"" + version + "\"").header("Idempotency-Key", key)
				.contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"" + decision + "\"}"));
	}

	private org.springframework.test.web.servlet.ResultActions changeStatus(UUID userId, UUID planId, long version,
			String body) throws Exception {
		return mvc.perform(put("/api/v1/support-plans/{id}/status", planId).with(user(userId))
				.header("If-Match", "\"" + version + "\"").contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private UUID activePlan(UUID userId, String key) throws Exception {
		var planId = planId(createPlan(userId, evaluation(userId, "MINIMAL", "MINIMAL"), key + "-create"));
		activate(userId, planId, key + "-activate");
		return planId;
	}

	private void activate(UUID userId, UUID planId, String key) throws Exception {
		mvc.perform(post("/api/v1/support-plans/{id}/activate", planId).with(user(userId))
				.header("If-Match", "\"0\"").header("Idempotency-Key", key))
				.andExpect(status().isOk()).andExpect(header().string("ETag", "\"1\""));
	}

	private JsonNode createPlan(UUID userId, UUID evaluationId, String key) throws Exception {
		var response = mvc.perform(post("/api/v1/support-plans").with(user(userId))
				.header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body(evaluationId)))
				.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		return objectMapper.readTree(response);
	}

	private JsonNode firstSlotChoice(JsonNode draft) {
		var slot = draft.path("slots").get(0);
		var choices = objectMapper.createObjectNode();
		choices.putArray("slotSelections").addObject().put("slotId", slot.path("slotId").asText())
				.put("resourceId", slot.path("selectedResource").path("resourceId").asText())
				.put("contentVersion", slot.path("selectedResource").path("contentVersion").asText());
		return choices;
	}

	private UUID planId(JsonNode plan) {
		return UUID.fromString(plan.path("supportPlanId").asText());
	}

	private UUID firstOccurrence(UUID userId) {
		return jdbc.sql("""
				select id from support_plan_activity_occurrence where user_id = :id
				order by scheduled_at, id limit 1
				""").param("id", userId).query(UUID.class).single();
	}

	private long countOccurrences(UUID userId) {
		return jdbc.sql("select count(*) from support_plan_activity_occurrence where user_id = :id")
				.param("id", userId).query(Long.class).single();
	}

	private long countPlans(UUID userId, String status) {
		return jdbc.sql("select count(*) from support_plan where user_id = :id and status = :status")
				.param("id", userId).param("status", status).query(Long.class).single();
	}

	private String planStatus(UUID planId) {
		return jdbc.sql("select status from support_plan where id = :id").param("id", planId)
				.query(String.class).single();
	}

	private LocalDate today() {
		return LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
	}

	private CurrentEntitlementResponse entitlement(UUID userId, ServicePackage servicePackage) {
		if (servicePackage == ServicePackage.FREE) {
			return new CurrentEntitlementResponse(userId, ServicePackage.FREE, EntitlementSource.DEFAULT_FREE, null,
					null, null, "service-entitlement-v1", 0, Instant.parse("2026-09-19T00:00:00Z"));
		}
		return new CurrentEntitlementResponse(userId, servicePackage, EntitlementSource.DEMO, "mb1541-test",
				Instant.parse("2026-09-18T00:00:00Z"), Instant.parse("2026-10-18T00:00:00Z"),
				"service-entitlement-v1", 1, Instant.parse("2026-09-19T00:00:00Z"));
	}

	private UUID evaluation(UUID userId, String phqLevel, String gadLevel) throws Exception {
		var phq9 = insertAssessment(userId, PHQ9_DEFINITION, "PHQ9", phqLevel);
		var gad7 = insertAssessment(userId, GAD7_DEFINITION, "GAD7", gadLevel);
		var response = mvc.perform(post("/api/v2/support-evaluations").with(user(userId))
				.header("Idempotency-Key", "support-evaluation-" + UUID.randomUUID())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"phq9AssessmentId\":\"" + phq9 + "\",\"gad7AssessmentId\":\"" + gad7 + "\"}"))
				.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		var evaluationId = UUID.fromString(objectMapper.readTree(response).path("supportEvaluationId").asText());
		jdbc.sql("""
				insert into screening_episode
				(id,user_id,purpose,status,phq9_assessment_id,gad7_assessment_id,support_evaluation_id,
				 created_at,updated_at,completed_at,version)
				values (:id,:userId,'INITIAL_CHECK','COMPLETED',:phq9,:gad7,:evaluation,now(),now(),now(),0)
				""").param("id", UUID.randomUUID()).param("userId", userId).param("phq9", phq9)
				.param("gad7", gad7).param("evaluation", evaluationId).update();
		return evaluationId;
	}

	private UUID insertProfile() {
		var userId = UUID.randomUUID();
		jdbc.sql("insert into user_profile (account_id,display_name) values (:id,'SupportPlan gap user')")
				.param("id", userId).update();
		return userId;
	}

	private UUID insertAssessment(UUID userId, UUID definitionId, String instrument, String level) {
		var id = UUID.randomUUID();
		jdbc.sql("""
				insert into assessment_submission
					(id,user_id,definition_id,idempotency_key,request_hash,privacy_policy_version,submitted_at)
				values (:id,:userId,:definitionId,:key,:hash,'privacy-capstone-v3',now())
				""").param("id", id).param("userId", userId).param("definitionId", definitionId)
				.param("key", "assessment-" + UUID.randomUUID()).param("hash", "0".repeat(64)).update();
		boolean gad7 = instrument.equals("GAD7");
		int score = switch (level) { case "MINIMAL" -> 3; case "MILD" -> 7; default -> 12; };
		jdbc.sql("""
				insert into assessment_result
					(submission_id,total_score,screening_level,scoring_version,safety_item_positive,
					 safety_status,safety_policy_version,disclaimer_code,calculated_at)
				values (:id,:score,:level,:scoringVersion,:positive,:safetyStatus,:safetyPolicy,
				'SCREENING_NOT_DIAGNOSIS',now())
				""").param("id", id).param("score", score).param("level", level)
				.param("scoringVersion", gad7 ? "gad7-standard-bands-v1" : "phq9-standard-bands-v1")
				.param("positive", gad7 ? null : false)
				.param("safetyStatus", gad7 ? "NOT_APPLICABLE" : "NEGATIVE_SAFETY_SCREEN")
				.param("safetyPolicy", gad7 ? null : "MB-SAFETY-PHQ9-001-v1").update();
		return id;
	}

	/** Minimal reassessment snapshot whose screening trend matches the user's only DRAFT plan evidence. */
	private UUID insertReassessmentSummary(UUID userId) throws Exception {
		var id = UUID.randomUUID();
		var jobId = UUID.randomUUID();
		var end = Instant.now().minusSeconds(60);
		var currentStart = end.minusSeconds(14L * 24 * 60 * 60);
		var previousStart = currentStart.minusSeconds(14L * 24 * 60 * 60);
		var snapshot = objectMapper.createObjectNode();
		snapshot.put("summaryId", id.toString()).put("summaryVersion", "reassessment-summary-v2")
				.put("composedAt", end.toString()).put("disclaimerCode", "FOUR_DIMENSIONS_NOT_COMBINED");
		snapshot.putObject("previousPeriod").put("startAt", previousStart.toString())
				.put("endAt", currentStart.toString());
		snapshot.putObject("currentPeriod").put("startAt", currentStart.toString()).put("endAt", end.toString());
		var draftEvidence = jdbc.sql("""
				select evaluation.phq9_assessment_id, evaluation.gad7_assessment_id
				from support_plan plan
				join support_evaluation_v2 evaluation on evaluation.id = plan.support_evaluation_id
				where plan.user_id = :userId and plan.status = 'DRAFT'
				""").param("userId", userId).query((row, number) -> List.of(
				row.getObject("phq9_assessment_id", UUID.class),
				row.getObject("gad7_assessment_id", UUID.class))).single();
		var trends = snapshot.putObject("screening").put("state", "INSUFFICIENT_DATA").putArray("trends");
		for (int index = 0; index < 2; index++) {
			var trend = trends.addObject().put("instrument", index == 0 ? "PHQ9" : "GAD7")
					.put("state", "INSUFFICIENT_DATA").put("scoringVersion", "test-v1");
			trend.putNull("previous");
			trend.putObject("current").put("assessmentId", draftEvidence.get(index).toString())
					.put("questionnaireVersion", "test-v1").put("submittedAt", end.toString())
					.put("totalScore", 0).put("screeningLevel", "MINIMAL");
			trend.putNull("rawDelta").put("direction", "INSUFFICIENT_DATA");
		}
		var journal = snapshot.putObject("journalContext");
		journal.put("state", "UNAVAILABLE").put("unavailableReason", "DEPENDENCY_UNAVAILABLE")
				.put("jobId", jobId.toString());
		journal.putNull("analysisId");
		for (String field : List.of("sourceJournalRevisions", "contextSignals", "emotionIndicators",
				"recurringThemes", "changesComparedWithPreviousPeriod", "preferences", "barriers",
				"helpfulPatterns")) journal.putArray(field);
		journal.putNull("dataCoverage").putNull("provenance");
		var engagement = snapshot.putObject("supportPlanEngagement").put("state", "INSUFFICIENT_DATA");
		engagement.putObject("previousPeriod").put("completedCount", 0).put("skippedCount", 0);
		engagement.putObject("currentPeriod").put("completedCount", 0).put("skippedCount", 0);
		engagement.putArray("sources");
		snapshot.putObject("selfReportedExperience").put("state", "INSUFFICIENT_DATA")
				.put("unavailableReason", "NOT_PROVIDED").putNull("source");
		snapshot.putObject("activityReflection").put("state", "INSUFFICIENT_DATA").putArray("sources");
		snapshot.putNull("userReflection");
		jdbc.sql("""
				insert into reassessment_summary
				(id,user_id,idempotency_key,request_hash,summary_version,journal_job_id,
				 previous_period_start,previous_period_end,current_period_start,current_period_end,
				 snapshot,composed_at)
				values (:id,:userId,:key,:hash,'reassessment-summary-v2',:jobId,
				 :previousStart,:currentStart,:currentStart,:end,cast(:snapshot as jsonb),:end)
				""").param("id", id).param("userId", userId).param("key", "reassessment-" + UUID.randomUUID())
				.param("hash", "1".repeat(64)).param("jobId", jobId)
				.param("previousStart", Timestamp.from(previousStart))
				.param("currentStart", Timestamp.from(currentStart)).param("end", Timestamp.from(end))
				.param("snapshot", objectMapper.writeValueAsString(snapshot)).update();
		return id;
	}

	private String replacementBody(UUID currentId, long currentVersion, UUID summaryId) {
		return "{\"currentSupportPlanId\":\"" + currentId + "\",\"currentVersion\":" + currentVersion
				+ ",\"reassessmentSummaryId\":\"" + summaryId + "\"}";
	}

	private String body(UUID evaluationId) {
		return "{\"sourceSupportEvaluationId\":\"" + evaluationId + "\"}";
	}

	private RequestPostProcessor user(UUID userId) {
		return jwt().jwt(token -> token.subject(userId.toString()).tokenValue("synthetic-user-token"))
				.authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}
}
