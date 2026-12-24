package com.mentalbridge.care.supportguide;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.care.CareTestProperties;
import com.mentalbridge.care.TestcontainersConfiguration;
import com.mentalbridge.care.resourceeligibility.ResourceEligibilityClient;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.EligibilityRole;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceCategory;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceEligibilityBatchRequest;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceEligibilityBatchResponse;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceEligibilityOutcome;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceEligibilityReasonCode;
import com.mentalbridge.care.resourceeligibility.generated.ResourceEligibilityContract.ResourceEligibilityResult;

/** MB-1541: Report5 UTCIDs for MB-036, MB-037, MB-038 and MB-041 (Support Guide). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class SupportGuideGapIntegrationTests extends CareTestProperties {

	private static final UUID PHQ9_DEFINITION = UUID.fromString("10000000-0000-0000-0000-000000000004");
	private static final UUID GAD7_DEFINITION = UUID.fromString("10000000-0000-0000-0000-000000000003");

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired ObjectMapper objectMapper;
	@MockitoBean ResourceEligibilityClient eligibility;

	@BeforeEach
	void eligibleResources() {
		when(eligibility.resolve(any(), anyString(), any())).thenAnswer(invocation -> {
			var request = (ResourceEligibilityBatchRequest) invocation.getArgument(0);
			var results = request.requests().stream().map(query -> new ResourceEligibilityResult(query.requestId(),
					query.resourceId(), query.contentVersion(), ResourceEligibilityOutcome.ELIGIBLE,
					ResourceEligibilityReasonCode.ELIGIBLE_MATCH, EligibilityRole.PRIMARY, UUID.randomUUID().toString(),
					ResourceCategory.ARTICLE, "Tài nguyên tổng hợp", "Nội dung tự hỗ trợ đã được rà soát.", null)).toList();
			return new ResourceEligibilityBatchResponse("content-eligibility-v1", "2026-09-17T06:00:00Z", results);
		});
	}

	@Test
	void mb036Utcid04SameKeyWithDifferentEvidenceConflicts() throws Exception {
		var owner = insertProfile();
		var phq9 = insertAssessment(owner, PHQ9_DEFINITION, "PHQ9", "MILD", false);
		var gad7 = insertAssessment(owner, GAD7_DEFINITION, "GAD7", "MILD", false);
		var otherGad7 = insertAssessment(owner, GAD7_DEFINITION, "GAD7", "MODERATE", false);
		generate(owner, "support-guide-gap-reuse-0001", phq9, gad7);

		mvc.perform(post("/api/v1/support-guides").with(user(owner, "FREE"))
				.header("Idempotency-Key", "support-guide-gap-reuse-0001")
				.contentType(MediaType.APPLICATION_JSON).content(body(phq9, otherGad7)))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"))
				.andExpect(jsonPath("$.detail")
						.value("Idempotency-Key was already used with different screening evidence"));
		assertThat(jdbc.sql("select count(*) from support_guide where user_id=:id").param("id", owner)
				.query(Long.class).single()).isEqualTo(1);
	}

	@Test
	void mb036Utcid05GenerateWithoutBearerTokenIsUnauthenticated() throws Exception {
		mvc.perform(post("/api/v1/support-guides").header("Idempotency-Key", "support-guide-gap-noauth-01")
				.contentType(MediaType.APPLICATION_JSON).content(body(UUID.randomUUID(), UUID.randomUUID())))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
				.andExpect(jsonPath("$.title").value("Authentication is required"));
	}

	@Test
	void mb036Utcid06SpecialistCannotGenerateAGuide() throws Exception {
		mvc.perform(post("/api/v1/support-guides")
				.with(jwt().jwt(token -> token.subject(UUID.randomUUID().toString()))
						.authorities(new SimpleGrantedAuthority("ROLE_SPECIALIST")))
				.header("Idempotency-Key", "support-guide-gap-specialist")
				.contentType(MediaType.APPLICATION_JSON).content(body(UUID.randomUUID(), UUID.randomUUID())))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("CARE_USER_REQUIRED"))
				.andExpect(jsonPath("$.title").value("A USER account is required"));
	}

	@Test
	void mb037Utcid02CursorWithLimitOneReturnsTheNextGuideWithoutOverlap() throws Exception {
		var owner = insertProfile();
		var older = generate(owner, "support-guide-gap-page-0001",
				insertAssessment(owner, PHQ9_DEFINITION, "PHQ9", "MILD", false),
				insertAssessment(owner, GAD7_DEFINITION, "GAD7", "MILD", false));
		var newer = generate(owner, "support-guide-gap-page-0002",
				insertAssessment(owner, PHQ9_DEFINITION, "PHQ9", "MODERATE", false),
				insertAssessment(owner, GAD7_DEFINITION, "GAD7", "MODERATE", false));

		var first = mvc.perform(get("/api/v1/support-guides?limit=1").with(user(owner, "FREE")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items.length()").value(1))
				.andExpect(jsonPath("$.items[0].supportGuideId").value(newer.toString()))
				.andExpect(jsonPath("$.hasMore").value(true))
				.andReturn().getResponse().getContentAsString();
		var cursor = objectMapper.readTree(first).path("nextCursor").asText();
		assertThat(cursor).isNotBlank();

		mvc.perform(get("/api/v1/support-guides").param("limit", "1").param("cursor", cursor)
				.with(user(owner, "FREE")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items.length()").value(1))
				.andExpect(jsonPath("$.items[0].supportGuideId").value(older.toString()))
				.andExpect(jsonPath("$.items[0].supportEvaluationId").isString())
				.andExpect(jsonPath("$.hasMore").value(false));
	}

	@Test
	void mb037Utcid03LimitFiftyIsAccepted() throws Exception {
		var owner = insertProfile();
		var guideId = generate(owner, "support-guide-gap-limit-050",
				insertAssessment(owner, PHQ9_DEFINITION, "PHQ9", "MILD", false),
				insertAssessment(owner, GAD7_DEFINITION, "GAD7", "MILD", false));

		mvc.perform(get("/api/v1/support-guides?limit=50").with(user(owner, "FREE")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items.length()").value(1))
				.andExpect(jsonPath("$.items[0].supportGuideId").value(guideId.toString()))
				.andExpect(jsonPath("$.hasMore").value(false));
	}

	@Test
	void mb037Utcid04LimitFiftyOneFailsValidation() throws Exception {
		mvc.perform(get("/api/v1/support-guides?limit=51").with(user(insertProfile(), "FREE")))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.title").value("Request validation failed"));
	}

	@Test
	void mb037Utcid05InvalidCursorIsRejected() throws Exception {
		mvc.perform(get("/api/v1/support-guides?cursor=not-a-valid-cursor").with(user(insertProfile(), "FREE")))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("INVALID_CURSOR"))
				.andExpect(jsonPath("$.detail").value("Support Guide cursor is invalid"));
	}

	@Test
	void mb038Utcid03UnknownGuideIdReturnsNotFound() throws Exception {
		mvc.perform(get("/api/v1/support-guides/{id}", UUID.randomUUID()).with(user(insertProfile(), "FREE")))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("SUPPORT_GUIDE_NOT_FOUND"))
				.andExpect(jsonPath("$.detail").value("Support Guide was not found"));
	}

	@Test
	void mb038Utcid04MalformedGuideIdFailsValidation() throws Exception {
		mvc.perform(get("/api/v1/support-guides/{id}", "not-a-uuid").with(user(insertProfile(), "FREE")))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
	}

	@Test
	void mb038Utcid05GuideDetailWithoutBearerTokenIsUnauthenticated() throws Exception {
		mvc.perform(get("/api/v1/support-guides/{id}", UUID.randomUUID()))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
	}

	@Test
	void mb041Utcid02FreeUserWithoutPositiveFlagGetsDirectSafetyGuidanceWithoutBooking() throws Exception {
		var owner = insertProfile();
		var phq9 = insertAssessment(owner, PHQ9_DEFINITION, "PHQ9", "MILD", false);
		var gad7 = insertAssessment(owner, GAD7_DEFINITION, "GAD7", "MILD", false);

		var response = mvc.perform(post("/api/v1/support-guides").with(user(owner, "FREE"))
				.header("Idempotency-Key", "support-guide-gap-immediate-1")
				.contentType(MediaType.APPLICATION_JSON).content(body(phq9, gad7)))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.safety.status").value("NEGATIVE_SAFETY_SCREEN"))
				.andExpect(jsonPath("$.safety.guidanceCode").value("STANDARD_SAFETY_REMINDER"))
				.andExpect(jsonPath("$.safety.guidance").isNotEmpty())
				.andReturn().getResponse().getContentAsString();

		assertThat(response).doesNotContain("appointmentId", "booking", "diagnosis", "treatment");
	}

	private UUID generate(UUID owner, String key, UUID phq9, UUID gad7) throws Exception {
		var response = mvc.perform(post("/api/v1/support-guides").with(user(owner, "FREE"))
				.header("Idempotency-Key", key)
				.contentType(MediaType.APPLICATION_JSON).content(body(phq9, gad7)))
				.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		return UUID.fromString(objectMapper.readTree(response).path("supportGuideId").asText());
	}

	private UUID insertProfile() {
		var userId = UUID.randomUUID();
		jdbc.sql("insert into user_profile (account_id,display_name) values (:id,'Support Guide gap user')")
				.param("id", userId).update();
		return userId;
	}

	private UUID insertAssessment(UUID userId, UUID definitionId, String instrument, String level, boolean positive) {
		var id = UUID.randomUUID();
		jdbc.sql("""
				insert into assessment_submission
					(id,user_id,definition_id,idempotency_key,request_hash,privacy_policy_version,submitted_at)
				values (:id,:userId,:definitionId,:key,:hash,'privacy-capstone-v3',now())
				""").param("id", id).param("userId", userId).param("definitionId", definitionId)
				.param("key", "assessment-" + UUID.randomUUID()).param("hash", "0".repeat(64)).update();
		boolean gad7 = instrument.equals("GAD7");
		jdbc.sql("""
				insert into assessment_result
					(submission_id,total_score,screening_level,scoring_version,safety_item_positive,
					 safety_status,safety_policy_version,disclaimer_code,calculated_at)
				values (:id,:score,:level,:scoringVersion,:positive,:safetyStatus,:safetyPolicy,
				'SCREENING_NOT_DIAGNOSIS',now())
				""").param("id", id).param("score", "MODERATE".equals(level) ? 10 : 5).param("level", level)
				.param("scoringVersion", gad7 ? "gad7-standard-bands-v1" : "phq9-standard-bands-v1")
				.param("positive", gad7 ? null : positive)
				.param("safetyStatus", gad7 ? "NOT_APPLICABLE" : positive ? "POSITIVE_SAFETY_SCREEN" : "NEGATIVE_SAFETY_SCREEN")
				.param("safetyPolicy", gad7 ? null : "MB-SAFETY-PHQ9-001-v1").update();
		return id;
	}

	private String body(UUID phq9, UUID gad7) {
		return "{\"phq9AssessmentId\":\"" + phq9 + "\",\"gad7AssessmentId\":\"" + gad7 + "\"}";
	}

	private RequestPostProcessor user(UUID userId, String plan) {
		return jwt().jwt(token -> token.subject(userId.toString()).claim("plan", plan).tokenValue("synthetic-user-token"))
				.authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}
}
