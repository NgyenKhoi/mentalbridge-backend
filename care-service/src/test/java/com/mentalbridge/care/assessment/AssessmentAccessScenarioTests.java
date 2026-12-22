package com.mentalbridge.care.assessment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.care.CareTestProperties;
import com.mentalbridge.care.TestcontainersConfiguration;

/**
 * Anonymous session, anonymous PHQ-9 submit/read, and owned history/detail scenarios
 * (MB-012, MB-015, MB-016, MB-017, MB-021, MB-022).
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class AssessmentAccessScenarioTests extends CareTestProperties {

	private static final UUID PHQ9_DEFINITION_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");
	private static final String TOKEN_HEADER = "X-Anonymous-Session-Token";

	@Autowired
	private MockMvc mvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void mb012Utcid02SecondGuestSessionIsIndependentOfTheFirst() throws Exception {
		var first = createSession();
		var second = createSession();

		assertThat(second.get("sessionId").asText()).isNotEqualTo(first.get("sessionId").asText());
		assertThat(second.get("sessionToken").asText()).isNotEqualTo(first.get("sessionToken").asText());
		assertThat(jdbc.sql("select count(*) from anonymous_assessment_session where id in (:first, :second)")
				.param("first", UUID.fromString(first.get("sessionId").asText()))
				.param("second", UUID.fromString(second.get("sessionId").asText())).query(Long.class).single())
				.isEqualTo(2);
	}

	@Test
	void mb012Utcid03BodylessGuestSessionHasFortyThreeCharacterTokenAndConfiguredTtl() throws Exception {
		var response = mvc.perform(post("/api/v1/anonymous-assessment-sessions"))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.sessionId").isNotEmpty())
				.andExpect(jsonPath("$.expiresAt").isNotEmpty())
				.andReturn();
		var session = json(response);
		assertThat(response.getResponse().getHeader("Location"))
				.isEqualTo("/api/v1/anonymous-assessment-sessions/" + session.get("sessionId").asText());
		assertThat(session.get("sessionToken").asText()).hasSize(43);
		// Test profile sets mentalbridge.care.assessment.anonymous-session-ttl to PT30M.
		assertThat(jdbc.sql("""
				select extract(epoch from expires_at - created_at)::bigint
				from anonymous_assessment_session where id = :id
				""").param("id", UUID.fromString(session.get("sessionId").asText())).query(Long.class).single())
				.isEqualTo(1800L);
	}

	@Test
	void mb015Utcid03SameKeySamePayloadReplaysTheOriginalAnonymousResult() throws Exception {
		var session = createSession();
		var key = "anon-replay-same-0001";
		var first = submitAnonymous(session, key, answers(1, 9)).andExpect(status().isCreated()).andReturn();
		var assessmentId = json(first).get("assessmentId").asText();

		submitAnonymous(session, key, answers(1, 9)).andExpect(status().isCreated())
				.andExpect(jsonPath("$.assessmentId").value(assessmentId))
				.andExpect(jsonPath("$.instrument").value("PHQ9"));
		assertThat(jdbc.sql("select count(*) from assessment_submission where anonymous_session_id = :id")
				.param("id", UUID.fromString(session.get("sessionId").asText())).query(Long.class).single())
				.isEqualTo(1);
	}

	@Test
	void mb015Utcid04SameKeyDifferentAnswersIsConflict() throws Exception {
		var session = createSession();
		var key = "anon-replay-diff-0001";
		submitAnonymous(session, key, answers(0, 9)).andExpect(status().isCreated());

		submitAnonymous(session, key, answers(2, 9)).andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"))
				.andExpect(jsonPath("$.detail").value("Idempotency key was reused with different assessment answers"));
	}

	@Test
	void mb015Utcid06EightPhq9AnswersAreIncomplete() throws Exception {
		var session = createSession();

		submitAnonymous(session, "anon-incomplete-00001", answers(1, 8)).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.detail").value("Questionnaire answers are incomplete"))
				.andExpect(jsonPath("$.violations[0].code").value("INCOMPLETE_QUESTIONNAIRE"));
		assertThat(jdbc.sql("select count(*) from assessment_submission where anonymous_session_id = :id")
				.param("id", UUID.fromString(session.get("sessionId").asText())).query(Long.class).single())
				.isZero();
	}

	@Test
	void mb016Utcid01GuestReadsTheAssessmentOwnedByItsSession() throws Exception {
		var session = createSession();
		var assessmentId = submittedAnonymousId(session, "anon-read-owned-0001");

		readAnonymous(session, assessmentId).andExpect(status().isOk())
				.andExpect(jsonPath("$.assessmentId").value(assessmentId))
				.andExpect(jsonPath("$.result.totalScore").value(9))
				.andExpect(jsonPath("$.expiresAt").isNotEmpty());
	}

	@Test
	void mb016Utcid04UnknownAnonymousAssessmentIsNotFound() throws Exception {
		var session = createSession();

		readAnonymous(session, UUID.randomUUID().toString()).andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("ASSESSMENT_NOT_FOUND"))
				.andExpect(jsonPath("$.detail").value("Assessment was not found"));
	}

	@Test
	void mb017Utcid01SessionJustBeforeExpiryStillReadsItsResult() throws Exception {
		var session = createSession();
		var assessmentId = submittedAnonymousId(session, "anon-before-expiry-01");
		jdbc.sql("update anonymous_assessment_session set expires_at = :expiresAt where id = :id")
				.param("expiresAt", OffsetDateTime.now().plusMinutes(1))
				.param("id", UUID.fromString(session.get("sessionId").asText())).update();

		readAnonymous(session, assessmentId).andExpect(status().isOk())
				.andExpect(jsonPath("$.assessmentId").value(assessmentId));
	}

	@Test
	void mb021Utcid03LimitOneReturnsOneOwnedItemAndACursor() throws Exception {
		var ownerId = insertProfile();
		var otherId = insertProfile();
		var olderId = submitAuthenticated(ownerId, "history-limit-older-01");
		var newerId = submitAuthenticated(ownerId, "history-limit-newer-01");
		submitAuthenticated(otherId, "history-limit-other-01");
		setSubmittedAt(olderId, "2026-09-05T09:00:00Z");
		setSubmittedAt(newerId, "2026-09-05T10:00:00Z");

		var page = mvc.perform(get("/api/v1/assessments").queryParam("limit", "1").with(user(ownerId)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items.length()").value(1))
				.andExpect(jsonPath("$.items[0].assessmentId").value(newerId))
				.andExpect(jsonPath("$.hasMore").value(true))
				.andExpect(jsonPath("$.nextCursor").isNotEmpty())
				.andReturn();

		mvc.perform(get("/api/v1/assessments").queryParam("limit", "1")
				.queryParam("cursor", json(page).get("nextCursor").asText()).with(user(ownerId)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items.length()").value(1))
				.andExpect(jsonPath("$.items[0].assessmentId").value(olderId))
				.andExpect(jsonPath("$.hasMore").value(false));
	}

	@Test
	void mb021Utcid04LimitFiftyOneIsRejected() throws Exception {
		mvc.perform(get("/api/v1/assessments").queryParam("limit", "51").with(user(insertProfile())))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.detail").value("Request validation failed"));
	}

	@Test
	void mb021Utcid06HistoryWithoutBearerIsUnauthorized() throws Exception {
		expectUnauthenticated(mvc.perform(get("/api/v1/assessments")));
	}

	@Test
	void mb022Utcid02UnknownAssessmentIsNotFound() throws Exception {
		expectAssessmentNotFound(mvc.perform(get("/api/v1/assessments/{assessmentId}", UUID.randomUUID())
				.with(user(insertProfile()))));
	}

	@Test
	void mb022Utcid03AssessmentOwnedByAnotherUserIsNotFound() throws Exception {
		var foreignId = submitAuthenticated(insertProfile(), "detail-foreign-owner-01");

		expectAssessmentNotFound(mvc.perform(get("/api/v1/assessments/{assessmentId}", foreignId)
				.with(user(insertProfile()))));
	}

	@Test
	void mb022Utcid04MalformedAssessmentIdIsRejected() throws Exception {
		mvc.perform(get("/api/v1/assessments/not-a-uuid").with(user(insertProfile())))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.detail").value("Request validation failed"));
	}

	@Test
	void mb022Utcid05DetailWithoutBearerIsUnauthorized() throws Exception {
		expectUnauthenticated(mvc.perform(get("/api/v1/assessments/{assessmentId}", UUID.randomUUID())));
	}

	private JsonNode createSession() throws Exception {
		return json(mvc.perform(post("/api/v1/anonymous-assessment-sessions")).andExpect(status().isCreated()).andReturn());
	}

	private ResultActions submitAnonymous(JsonNode session, String key,
			int[] values) throws Exception {
		return mvc.perform(post("/api/v1/anonymous-assessment-sessions/{sessionId}/assessments",
				session.get("sessionId").asText()).header(TOKEN_HEADER, session.get("sessionToken").asText())
				.header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body(values)));
	}

	private String submittedAnonymousId(JsonNode session, String key) throws Exception {
		return json(submitAnonymous(session, key, answers(1, 9)).andExpect(status().isCreated()).andReturn())
				.get("assessmentId").asText();
	}

	private ResultActions readAnonymous(JsonNode session, String assessmentId)
			throws Exception {
		return mvc.perform(get("/api/v1/anonymous-assessment-sessions/{sessionId}/assessments/{assessmentId}",
				session.get("sessionId").asText(), assessmentId).header(TOKEN_HEADER, session.get("sessionToken").asText()));
	}

	private String submitAuthenticated(UUID userId, String key) throws Exception {
		return json(mvc.perform(post("/api/v1/assessments").with(user(userId)).header("Idempotency-Key", key)
				.contentType(MediaType.APPLICATION_JSON).content(body(answers(1, 9))))
				.andExpect(status().isCreated()).andReturn()).get("assessmentId").asText();
	}

	private void setSubmittedAt(String assessmentId, String submittedAt) {
		jdbc.sql("update assessment_submission set submitted_at = :submittedAt where id = :id")
				.param("submittedAt", OffsetDateTime.parse(submittedAt)).param("id", UUID.fromString(assessmentId))
				.update();
	}

	private void expectUnauthenticated(ResultActions result) throws Exception {
		result.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
				.andExpect(jsonPath("$.title").value("Authentication is required"));
	}

	private void expectAssessmentNotFound(ResultActions result) throws Exception {
		result.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("ASSESSMENT_NOT_FOUND"))
				.andExpect(jsonPath("$.detail").value("Assessment was not found"));
	}

	private UUID insertProfile() {
		var userId = UUID.randomUUID();
		jdbc.sql("insert into user_profile (account_id, display_name) values (:id, 'Assessment scenario user')")
				.param("id", userId).update();
		jdbc.sql("""
				insert into consent_decision
				(id, user_id, consent_type, policy_version, granted, idempotency_key, request_hash, decided_at)
				values (:id, :userId, 'PRIVACY_POLICY', 'privacy-capstone-v3', true,
				        'assessment-scenario-consent-01', :requestHash, now())
				""").param("id", UUID.randomUUID()).param("userId", userId)
				.param("requestHash", "0".repeat(64)).update();
		return userId;
	}

	private static int[] answers(int value, int count) {
		var values = new int[count];
		Arrays.fill(values, value);
		return values;
	}

	private static String body(int[] values) {
		var answerJson = new StringBuilder();
		for (var index = 0; index < values.length; index++) {
			if (index > 0) {
				answerJson.append(',');
			}
			answerJson.append("{\"questionId\":\"11000000-0000-0000-0000-")
					.append(String.format("%012d", index + 1)).append("\",\"value\":").append(values[index]).append('}');
		}
		return "{\"questionnaireDefinitionId\":\"" + PHQ9_DEFINITION_ID
				+ "\",\"privacyPolicyVersion\":\"privacy-capstone-v3\",\"privacyDisclosureAcknowledged\":true,\"answers\":["
				+ answerJson + "]}";
	}

	private static RequestPostProcessor user(UUID userId) {
		return jwt().jwt(token -> token.subject(userId.toString())).authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}

	private JsonNode json(MvcResult result) throws Exception {
		return objectMapper.readTree(result.getResponse().getContentAsString());
	}
}
