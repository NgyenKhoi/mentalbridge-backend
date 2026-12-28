package com.mentalbridge.care.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.care.CareTestProperties;
import com.mentalbridge.care.TestcontainersConfiguration;
import com.mentalbridge.care.consent.ConsentService;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class ProfileConsentHistoryIntegrationTests extends CareTestProperties {

	private static final UUID DEFINITION_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired PlatformTransactionManager transactionManager;
	@Autowired ObjectMapper objectMapper;
	@MockitoSpyBean ConsentService consents;

	@Test
	void firstTimeUserGetsProfileOnboardingStateAndEmptyConsents() throws Exception {
		var userId = UUID.randomUUID();

		mvc.perform(get("/api/v1/profile").with(user(userId)))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PROFILE_NOT_FOUND"));
		mvc.perform(get("/api/v1/consents").with(user(userId)))
				.andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.decisions.length()").value(0));
		mvc.perform(get("/api/v1/consents/ai-authorizations").with(user(userId)))
				.andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.chat.consentType").value("AI_PROCESSING"))
				.andExpect(jsonPath("$.chat.reason").value("MISSING"))
				.andExpect(jsonPath("$.chat.policyVersion").isEmpty())
				.andExpect(jsonPath("$.context.consentType").value("AI_CONTEXT_PROCESSING"))
				.andExpect(jsonPath("$.context.reason").value("MISSING"))
				.andExpect(jsonPath("$.context.decidedAt").isEmpty());
	}

	@Test
	void contextDisclosureAndDependentSnapshotAreOwnedVersionedAndNonCacheable() throws Exception {
		var userId = createProfile();
		mvc.perform(get("/api/v1/ai-context-processing-disclosures/current"))
				.andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.title").value("AI dùng bối cảnh"))
				.andExpect(jsonPath("$.version").value("ai-context-processing-capstone-v1"));
		mvc.perform(get("/api/v1/ai-context-processing-disclosures/current").param("locale", "en-US"))
				.andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.code").value("AI_CONTEXT_DISCLOSURE_NOT_FOUND"));
		mvc.perform(post("/api/v1/consent-decisions").with(user(userId)).header("Idempotency-Key", "context-needs-chat-0001")
				.contentType(MediaType.APPLICATION_JSON).content(contextConsentBody(true)))
				.andExpect(status().isConflict()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.code").value("AI_PROCESSING_CONSENT_REQUIRED"));
		mvc.perform(post("/api/v1/consent-decisions").with(user(userId)).header("Idempotency-Key", "chat-before-context-001")
				.contentType(MediaType.APPLICATION_JSON).content(aiConsentBody(true))).andExpect(status().isCreated());
		mvc.perform(post("/api/v1/consent-decisions").with(user(userId)).header("Idempotency-Key", "context-grant-with-chat-01")
				.contentType(MediaType.APPLICATION_JSON).content(contextConsentBody(true))).andExpect(status().isCreated());
		mvc.perform(get("/api/v1/consents/ai-authorizations").with(user(userId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.chat.authorized").value(true))
				.andExpect(jsonPath("$.context.authorized").value(true));
		mvc.perform(post("/api/v1/consent-decisions").with(user(userId)).header("Idempotency-Key", "chat-suspend-context-001")
				.contentType(MediaType.APPLICATION_JSON).content(aiConsentBody(false))).andExpect(status().isCreated());
		mvc.perform(get("/api/v1/consents/ai-authorizations").with(user(userId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.chat.reason").value("REVOKED"))
				.andExpect(jsonPath("$.context.authorized").value(false))
				.andExpect(jsonPath("$.context.reason").value("DEPENDENCY_REQUIRED"));
		mvc.perform(get("/api/v1/consents/ai-authorizations").with(user(UUID.randomUUID())))
				.andExpect(status().isOk()).andExpect(jsonPath("$.context.reason").value("MISSING"));
		mvc.perform(get("/api/v1/consents/ai-authorizations"))
				.andExpect(status().isUnauthorized()).andExpect(header().string("Cache-Control", "no-store"));
		mvc.perform(get("/api/v1/consents/ai-authorizations")
				.with(jwt().jwt(token -> token.subject(userId.toString())).authorities(new SimpleGrantedAuthority("ROLE_SPECIALIST"))))
				.andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store"));
	}

	@Test
	void unavailableConsentAuthorityReturns503WithoutDetails() throws Exception {
		var owner = UUID.randomUUID();
		doThrow(new CannotCreateTransactionException("synthetic private database address"))
				.when(consents).authorizeAiPurposes(owner);
		mvc.perform(get("/api/v1/consents/ai-authorizations").with(user(owner)))
				.andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"))
				.andExpect(jsonPath("$.code").value("CONSENT_UNAVAILABLE"))
				.andExpect(jsonPath("$.detail").value("Current consent authority is unavailable"));
	}

	@Test
	void firstProfileSaveThatLosesToAConcurrentSaveReturnsVersionMismatch() throws Exception {
		var userId = UUID.randomUUID();
		var executor = Executors.newSingleThreadExecutor();
		var transaction = transactionManager.getTransaction(new DefaultTransactionDefinition());
		try {
			jdbc.sql("insert into user_profile (account_id,display_name) values (:id,'Winning profile')")
					.param("id", userId).update();
			var losing = executor.submit(() -> mvc.perform(put("/api/v1/profile").with(user(userId))
					.contentType(MediaType.APPLICATION_JSON).content(profileBody("Losing profile")))
					.andReturn().getResponse());
			awaitBlockedInsert();
			transactionManager.commit(transaction);
			var response = losing.get(10, TimeUnit.SECONDS);
			assertThat(response.getStatus()).isEqualTo(412);
			assertThat(response.getContentAsString()).contains("PROFILE_VERSION_MISMATCH");
		}
		finally {
			if (!transaction.isCompleted()) transactionManager.rollback(transaction);
			executor.shutdownNow();
		}
		mvc.perform(get("/api/v1/profile").with(user(userId))).andExpect(status().isOk())
				.andExpect(jsonPath("$.displayName").value("Winning profile"));
	}

	private void awaitBlockedInsert() throws InterruptedException {
		for (int attempt = 0; attempt < 250; attempt++) {
			if (jdbc.sql("select exists (select 1 from pg_locks where not granted)").query(Boolean.class).single()) return;
			Thread.sleep(20);
		}
		throw new AssertionError("The concurrent insert did not wait for the uncommitted row");
	}

	@Test
	void profileUsesJwtOwnershipAndOptimisticConcurrency() throws Exception {
		var userId = UUID.randomUUID();
		mvc.perform(put("/api/v1/profile").with(user(userId)).contentType(MediaType.APPLICATION_JSON)
				.content("{\"displayName\":\"Lan\",\"dateOfBirth\":\"2000-01-01\",\"gender\":\"OTHER\"}"))
				.andExpect(status().isCreated()).andExpect(header().string("ETag", "\"0\""))
				.andExpect(jsonPath("$.accountId").value(userId.toString()))
				.andExpect(jsonPath("$.locale").value("vi-VN"))
				.andExpect(jsonPath("$.timezone").value("Asia/Ho_Chi_Minh"))
				.andExpect(jsonPath("$.reminderEnabled").value(false));

		mvc.perform(put("/api/v1/profile").with(user(userId)).contentType(MediaType.APPLICATION_JSON)
				.content(profileBody("Lan stale")))
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("PROFILE_VERSION_REQUIRED"));

		mvc.perform(put("/api/v1/profile").with(user(userId)).header("If-Match", "\"0\"")
				.contentType(MediaType.APPLICATION_JSON).content(profileBody("Lan updated")))
				.andExpect(status().isOk()).andExpect(header().string("ETag", "\"1\""))
				.andExpect(jsonPath("$.displayName").value("Lan updated"));

		mvc.perform(get("/api/v1/profile").with(user(UUID.randomUUID())))
				.andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PROFILE_NOT_FOUND"));
		mvc.perform(get("/api/v1/profile").with(jwt().jwt(token -> token.subject(UUID.randomUUID().toString()))
				.authorities(new SimpleGrantedAuthority("ROLE_SPECIALIST"))))
				.andExpect(status().isForbidden());
		mvc.perform(put("/api/v1/profile").with(user(UUID.randomUUID())).contentType(MediaType.APPLICATION_JSON)
				.content(profileBody("Invalid timezone").replace("Asia/Ho_Chi_Minh", "not-a-timezone")))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
		mvc.perform(put("/api/v1/profile").with(user(UUID.randomUUID())).contentType(MediaType.APPLICATION_JSON)
				.content("{\"displayName\":\"Invalid date\",\"dateOfBirth\":\"not-a-date\"}"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.violations[0].field").value("dateOfBirth"))
				.andExpect(jsonPath("$.violations[0].code").value("INVALID_DATE"));
	}

	@Test
	void consentIsBackendVersionedAppendOnlyIdempotentAndRevocable() throws Exception {
		var userId = createProfile();
		mvc.perform(get("/api/v1/privacy-disclosures/current"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.version").value("privacy-capstone-v3"))
				.andExpect(jsonPath("$.capstoneOnly").value(true));

		var grant = consentBody(true);
		var first = mvc.perform(post("/api/v1/consent-decisions").with(user(userId))
				.header("Idempotency-Key", "profile-consent-grant-0001")
				.contentType(MediaType.APPLICATION_JSON).content(grant))
				.andExpect(status().isCreated()).andExpect(jsonPath("$.granted").value(true)).andReturn();
		var decisionId = objectMapper.readTree(first.getResponse().getContentAsString()).get("decisionId").asText();

		mvc.perform(post("/api/v1/consent-decisions").with(user(userId))
				.header("Idempotency-Key", "profile-consent-grant-0001")
				.contentType(MediaType.APPLICATION_JSON).content(grant))
				.andExpect(status().isCreated()).andExpect(jsonPath("$.decisionId").value(decisionId));
		mvc.perform(post("/api/v1/consent-decisions").with(user(userId))
				.header("Idempotency-Key", "profile-consent-grant-0001")
				.contentType(MediaType.APPLICATION_JSON).content(consentBody(false)))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
		var assessment = mvc.perform(post("/api/v1/assessments").with(user(userId))
				.header("Idempotency-Key", "pre-revoke-assessment-0001")
				.contentType(MediaType.APPLICATION_JSON).content(assessmentBody(0)))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.privacyPolicyVersion").value("privacy-capstone-v3"))
				.andReturn();
		var assessmentId = objectMapper.readTree(assessment.getResponse().getContentAsString()).get("assessmentId")
				.asText();

		mvc.perform(post("/api/v1/consent-decisions").with(user(userId))
				.header("Idempotency-Key", "profile-consent-revoke-001")
				.contentType(MediaType.APPLICATION_JSON).content(consentBody(false)))
				.andExpect(status().isCreated());
		mvc.perform(get("/api/v1/consents").with(user(userId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.decisions.length()").value(1))
				.andExpect(jsonPath("$.decisions[0].granted").value(false));
		mvc.perform(post("/api/v1/assessments").with(user(userId))
				.header("Idempotency-Key", "revoked-assessment-0001")
				.contentType(MediaType.APPLICATION_JSON).content(assessmentBody(0)))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PRIVACY_DISCLOSURE_REQUIRED"));
		mvc.perform(get("/api/v1/assessments/{assessmentId}", assessmentId).with(user(userId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.assessmentId").value(assessmentId))
				.andExpect(jsonPath("$.privacyPolicyVersion").value("privacy-capstone-v3"));
	}

	@Test
	void aiProcessingConsentIsIndependentNarrowAndRevocable() throws Exception {
		var userId = createProfile();
		mvc.perform(get("/api/v1/ai-processing-disclosures/current"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.consentType").value("AI_PROCESSING"))
				.andExpect(jsonPath("$.version").value("ai-processing-capstone-v2"));
		mvc.perform(get("/api/v1/consents/ai-processing/authorization").with(user(userId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.authorized").value(false))
				.andExpect(jsonPath("$.reason").value("MISSING"));
		mvc.perform(get("/api/v1/consents/ai-processing/authorization")
				.with(jwt().jwt(token -> token.subject(userId.toString()))
						.authorities(new SimpleGrantedAuthority("ROLE_SPECIALIST"))))
				.andExpect(status().isForbidden());

		mvc.perform(post("/api/v1/consent-decisions").with(user(userId))
				.header("Idempotency-Key", "ai-consent-grant-000001")
				.contentType(MediaType.APPLICATION_JSON).content(aiConsentBody(true)))
				.andExpect(status().isCreated()).andExpect(jsonPath("$.consentType").value("AI_PROCESSING"));
		mvc.perform(get("/api/v1/consents").with(user(userId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.decisions.length()").value(1));
		mvc.perform(get("/api/v1/consents/ai-processing/authorization").with(user(userId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.authorized").value(true))
				.andExpect(jsonPath("$.reason").value("GRANTED"));

		mvc.perform(post("/api/v1/consent-decisions").with(user(userId))
				.header("Idempotency-Key", "ai-consent-revoke-0001")
				.contentType(MediaType.APPLICATION_JSON).content(aiConsentBody(false)))
				.andExpect(status().isCreated());
		mvc.perform(get("/api/v1/consents/ai-processing/authorization").with(user(userId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.authorized").value(false))
				.andExpect(jsonPath("$.reason").value("REVOKED"));
	}

	@Test
	void consentTypesCannotReuseEachOthersPolicyVersion() throws Exception {
		var userId = createProfile();
		mvc.perform(post("/api/v1/consent-decisions").with(user(userId))
				.header("Idempotency-Key", "wrong-ai-policy-00001")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"consentType\":\"AI_PROCESSING\",\"policyVersion\":\"privacy-capstone-v3\",\"granted\":true}"))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AI_PROCESSING_DISCLOSURE_REQUIRED"));
	}

	@Test
	void historyUsesStableCursorAndReturnsSummaryOnly() throws Exception {
		var userId = createProfile();
		grant(userId, "history-consent-grant-01");
		for (var index = 0; index < 3; index++) {
			mvc.perform(post("/api/v1/assessments").with(user(userId))
					.header("Idempotency-Key", "history-assessment-000" + index)
					.contentType(MediaType.APPLICATION_JSON).content(assessmentBody(index)))
					.andExpect(status().isCreated());
			Thread.sleep(2);
		}

		var first = mvc.perform(get("/api/v1/assessments").with(user(userId)).queryParam("limit", "2"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2))
				.andExpect(jsonPath("$.hasMore").value(true)).andExpect(jsonPath("$.items[0].answers").doesNotExist())
				.andReturn();
		var cursor = objectMapper.readTree(first.getResponse().getContentAsString()).get("nextCursor").asText();
		var second = mvc.perform(get("/api/v1/assessments").with(user(userId)).queryParam("limit", "2")
				.queryParam("cursor", cursor))
				.andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
				.andExpect(jsonPath("$.hasMore").value(false)).andReturn();
		assertThat(objectMapper.readTree(first.getResponse().getContentAsString()).get("items").get(1).get("assessmentId"))
				.isNotEqualTo(objectMapper.readTree(second.getResponse().getContentAsString()).get("items").get(0).get("assessmentId"));

		mvc.perform(get("/api/v1/assessments").with(user(userId)).queryParam("cursor", "not-a-cursor"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CURSOR"));
		mvc.perform(get("/api/v1/assessments").with(user(UUID.randomUUID())))
				.andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
	}

	private UUID createProfile() throws Exception {
		var userId = UUID.randomUUID();
		mvc.perform(put("/api/v1/profile").with(user(userId)).contentType(MediaType.APPLICATION_JSON)
				.content(profileBody("Care test user"))).andExpect(status().isCreated());
		return userId;
	}

	private void grant(UUID userId, String key) throws Exception {
		mvc.perform(post("/api/v1/consent-decisions").with(user(userId)).header("Idempotency-Key", key)
				.contentType(MediaType.APPLICATION_JSON).content(consentBody(true))).andExpect(status().isCreated());
	}

	private RequestPostProcessor user(UUID id) {
		return jwt().jwt(token -> token.subject(id.toString())).authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}

	private String profileBody(String displayName) {
		return "{\"displayName\":\"" + displayName
				+ "\",\"dateOfBirth\":\"2000-01-01\",\"gender\":\"OTHER\",\"locale\":\"vi-VN\","
				+ "\"timezone\":\"Asia/Ho_Chi_Minh\",\"reminderEnabled\":false}";
	}

	private String consentBody(boolean granted) {
		return "{\"consentType\":\"PRIVACY_POLICY\",\"policyVersion\":\"privacy-capstone-v3\",\"granted\":"
				+ granted + "}";
	}

	private String aiConsentBody(boolean granted) {
		return "{\"consentType\":\"AI_PROCESSING\",\"policyVersion\":\"ai-processing-capstone-v2\",\"granted\":"
				+ granted + "}";
	}

	private String contextConsentBody(boolean granted) {
		return "{\"consentType\":\"AI_CONTEXT_PROCESSING\",\"policyVersion\":\"ai-context-processing-capstone-v1\",\"granted\":" + granted + "}";
	}

	private String assessmentBody(int itemNine) {
		var values = new int[] { 1, 1, 1, 1, 1, 1, 1, 0, itemNine };
		var answers = new StringBuilder();
		for (var index = 0; index < values.length; index++) {
			if (index > 0) answers.append(',');
			answers.append("{\"questionId\":\"11000000-0000-0000-0000-")
					.append(String.format("%012d", index + 1)).append("\",\"value\":").append(values[index]).append('}');
		}
		return "{\"questionnaireDefinitionId\":\"" + DEFINITION_ID
				+ "\",\"privacyPolicyVersion\":\"privacy-capstone-v3\",\"privacyDisclosureAcknowledged\":true,\"answers\":["
				+ answers + "]}";
	}
}
