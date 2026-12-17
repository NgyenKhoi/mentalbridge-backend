package com.mentalbridge.care.screeningepisode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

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
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.care.CareTestProperties;
import com.mentalbridge.care.TestcontainersConfiguration;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class AnonymousSessionClaimIntegrationTests extends CareTestProperties {

	private static final String CLAIM = "/api/v1/screening-episodes/anonymous-session-claims";
	private static final UUID PHQ9_DEFINITION = UUID.fromString("10000000-0000-0000-0000-000000000004");
	private static final UUID GAD7_DEFINITION = UUID.fromString("10000000-0000-0000-0000-000000000003");

	@Autowired
	private MockMvc mvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private JdbcClient jdbc;

	@Test
	void explicitClaimSavesBothInstrumentsAsAuthenticatedEvidenceWithTheSameCombinedMeaning() throws Exception {
		var session = createSession();
		var phq9 = submitAnonymous(session, "PHQ9", 1);
		var gad7 = submitAnonymous(session, "GAD7", 1);
		var anonymousMeaning = json(mvc.perform(get("/api/v1/anonymous-assessment-sessions/{sessionId}/combined-meaning",
				session.id()).header("X-Anonymous-Session-Token", session.token())
				.queryParam("phq9AssessmentId", phq9.toString()).queryParam("gad7AssessmentId", gad7.toString()))
				.andExpect(status().isOk()).andReturn());

		var userId = UUID.randomUUID();
		mvc.perform(claim(userId, session))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("PROFILE_REQUIRED"))
				.andExpect(jsonPath("$.profileExists").value(false))
				.andExpect(jsonPath("$.assessments").isEmpty())
				.andExpect(jsonPath("$.screeningEpisode").doesNotExist());
		assertThat(userSubmissions(userId)).isZero();

		insertProfile(userId);
		var claimed = json(mvc.perform(claim(userId, session))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("CLAIMED"))
				.andExpect(jsonPath("$.profileExists").value(true))
				.andExpect(jsonPath("$.assessments.length()").value(2))
				.andExpect(jsonPath("$.assessments[0].instrument").value("PHQ9"))
				.andExpect(jsonPath("$.assessments[1].instrument").value("GAD7"))
				.andExpect(jsonPath("$.assessments[0].result.totalScore").value(9))
				.andExpect(jsonPath("$.assessments[1].result.totalScore").value(7))
				.andExpect(jsonPath("$.screeningEpisode.purpose").value("INITIAL_CHECK"))
				.andExpect(jsonPath("$.screeningEpisode.status").value("COMPLETED"))
				.andExpect(jsonPath("$.screeningEpisode.supportEvaluationId").isNotEmpty())
				.andExpect(jsonPath("$.screeningEpisode.presentationEvaluationId").isNotEmpty())
				.andReturn());
		var episode = claimed.get("screeningEpisode");
		assertThat(episode.get("phq9AssessmentId").asText()).isEqualTo(claimed.at("/assessments/0/assessmentId").asText())
				.isNotEqualTo(phq9.toString());
		assertThat(episode.get("gad7AssessmentId").asText()).isEqualTo(claimed.at("/assessments/1/assessmentId").asText());

		var meaning = json(mvc.perform(get("/api/v1/support-evaluations/{id}/combined-meaning",
				episode.get("presentationEvaluationId").asText()).with(user(userId)))
				.andExpect(status().isOk()).andReturn());
		assertThat(meaning.get("supportTier")).isEqualTo(anonymousMeaning.get("supportTier"));
		assertThat(meaning.get("baseMeaning")).isEqualTo(anonymousMeaning.get("baseMeaning"));
		assertThat(meaning.get("nextStep")).isEqualTo(anonymousMeaning.get("nextStep"));

		mvc.perform(claim(userId, session))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("CLAIMED"))
				.andExpect(jsonPath("$.assessments.length()").value(2))
				.andExpect(jsonPath("$.screeningEpisode.episodeId").value(episode.get("episodeId").asText()));
		assertThat(userSubmissions(userId)).isEqualTo(2);
		assertThat(jdbc.sql("select count(*) from screening_episode where user_id = :userId").param("userId", userId)
				.query(Long.class).single()).isOne();

		var otherUser = UUID.randomUUID();
		insertProfile(otherUser);
		mvc.perform(claim(otherUser, session))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("ANONYMOUS_SESSION_ALREADY_CLAIMED"));
		assertThat(userSubmissions(otherUser)).isZero();

		mvc.perform(get("/api/v1/anonymous-assessment-sessions/{sessionId}/assessments/{assessmentId}", session.id(),
				phq9).header("X-Anonymous-Session-Token", session.token()))
				.andExpect(status().isGone());
	}

	@Test
	void singleInstrumentClaimLeavesTheEpisodeOpenForTheRemainingInstrument() throws Exception {
		var phq9Session = createSession();
		submitAnonymous(phq9Session, "PHQ9", 0);
		var phq9User = UUID.randomUUID();
		insertProfile(phq9User);
		var phq9Claim = json(mvc.perform(claim(phq9User, phq9Session))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.assessments.length()").value(1))
				.andExpect(jsonPath("$.assessments[0].instrument").value("PHQ9"))
				.andExpect(jsonPath("$.screeningEpisode.status").value("IN_PROGRESS"))
				.andExpect(jsonPath("$.screeningEpisode.gad7AssessmentId").doesNotExist())
				.andReturn());
		var episodeId = phq9Claim.at("/screeningEpisode/episodeId").asText();
		mvc.perform(post("/api/v1/screening-episodes/{episodeId}/assessments/GAD7", episodeId).with(user(phq9User))
				.header("Idempotency-Key", "claim-remaining-gad7-0001").contentType(MediaType.APPLICATION_JSON)
				.content(body("GAD7", 0)))
				.andExpect(status().isCreated());
		mvc.perform(get("/api/v1/screening-episodes/current").with(user(phq9User)).queryParam("purpose", "INITIAL_CHECK"))
				.andExpect(jsonPath("$.episodeId").value(episodeId))
				.andExpect(jsonPath("$.status").value("READY"));

		var gad7Session = createSession();
		submitAnonymous(gad7Session, "GAD7", 0);
		var gad7User = UUID.randomUUID();
		insertProfile(gad7User);
		mvc.perform(claim(gad7User, gad7Session))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.assessments.length()").value(1))
				.andExpect(jsonPath("$.assessments[0].instrument").value("GAD7"))
				.andExpect(jsonPath("$.screeningEpisode.status").value("IN_PROGRESS"))
				.andExpect(jsonPath("$.screeningEpisode.phq9AssessmentId").doesNotExist())
				.andExpect(jsonPath("$.screeningEpisode.gad7AssessmentId").isNotEmpty());
	}

	@Test
	void gad7OnlyClaimThenPhq9CompletesTheEpisode() throws Exception {
		var session = createSession();
		submitAnonymous(session, "GAD7", 1);
		var userId = UUID.randomUUID();
		insertProfile(userId);
		var claimed = json(mvc.perform(claim(userId, session)).andExpect(status().isOk()).andReturn());
		var episodeId = claimed.at("/screeningEpisode/episodeId").asText();
		var gad7Id = claimed.at("/screeningEpisode/gad7AssessmentId").asText();

		mvc.perform(post("/api/v1/screening-episodes/{episodeId}/assessments/PHQ9", episodeId).with(user(userId))
				.header("Idempotency-Key", "claim-remaining-phq9-0001").contentType(MediaType.APPLICATION_JSON)
				.content(body("PHQ9", 1)))
				.andExpect(status().isCreated());
		mvc.perform(post("/api/v1/screening-episodes/{episodeId}/support-evaluation", episodeId).with(user(userId)))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.episode.status").value("COMPLETED"))
				.andExpect(jsonPath("$.episode.gad7AssessmentId").value(gad7Id))
				.andExpect(jsonPath("$.episode.phq9AssessmentId").isNotEmpty())
				.andExpect(jsonPath("$.episode.presentationEvaluationId").isNotEmpty());
		assertThat(userSubmissions(userId)).isEqualTo(2);
	}

	@Test
	void claimFailsClosedForExpiredWrongTokenEmptyAndConflictingSessions() throws Exception {
		var userId = UUID.randomUUID();
		insertProfile(userId);

		var expired = createSession();
		submitAnonymous(expired, "PHQ9", 0);
		jdbc.sql("update anonymous_assessment_session set created_at = :createdAt, expires_at = :expiresAt where id = :id")
				.param("createdAt", OffsetDateTime.now().minusHours(3))
				.param("expiresAt", OffsetDateTime.now().minusHours(1)).param("id", expired.id()).update();
		mvc.perform(claim(userId, expired))
				.andExpect(status().isGone())
				.andExpect(jsonPath("$.code").value("ANONYMOUS_SESSION_EXPIRED"));

		var valid = createSession();
		submitAnonymous(valid, "PHQ9", 0);
		mvc.perform(claim(userId, new Session(valid.id(), "x".repeat(43))))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("INVALID_ANONYMOUS_SESSION"));
		mvc.perform(post(CLAIM).with(user(userId)).contentType(MediaType.APPLICATION_JSON)
				.content("{\"sessionId\":\"" + valid.id() + "\"}"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("INVALID_ANONYMOUS_SESSION"));
		mvc.perform(post(CLAIM).header("X-Anonymous-Session-Token", valid.token())
				.contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":\"" + valid.id() + "\"}"))
				.andExpect(status().isUnauthorized());

		var empty = createSession();
		mvc.perform(claim(userId, empty))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("ANONYMOUS_SESSION_EMPTY"));

		var started = json(mvc.perform(post("/api/v1/screening-episodes").with(user(userId))
				.contentType(MediaType.APPLICATION_JSON).content("{\"purpose\":\"INITIAL_CHECK\"}")).andReturn());
		mvc.perform(post("/api/v1/screening-episodes/{episodeId}/assessments/PHQ9", started.get("episodeId").asText())
				.with(user(userId)).header("Idempotency-Key", "claim-own-phq9-evidence-01")
				.contentType(MediaType.APPLICATION_JSON).content(body("PHQ9", 0)))
				.andExpect(status().isCreated());
		mvc.perform(claim(userId, valid))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SCREENING_EPISODE_IN_PROGRESS"));

		assertThat(userSubmissions(userId)).isOne();
	}

	@Test
	void concurrentSameUserClaimsCreateOneEpisodeAndOneCopySet() throws Exception {
		var session = createSession();
		submitAnonymous(session, "PHQ9", 1);
		submitAnonymous(session, "GAD7", 1);
		var userId = UUID.randomUUID();
		insertProfile(userId);

		var start = new CountDownLatch(1);
		var first = concurrentClaim(start, userId, session);
		var second = concurrentClaim(start, userId, session);
		start.countDown();
		var results = List.of(first.join(), second.join());

		assertThat(results).extracting(result -> result.getResponse().getStatus()).containsOnly(200);
		var episodeId = json(results.get(0)).at("/screeningEpisode/episodeId").asText();
		assertThat(episodeId).isNotEmpty();
		assertThat(json(results.get(1)).at("/screeningEpisode/episodeId").asText()).isEqualTo(episodeId);
		assertThat(userSubmissions(userId)).isEqualTo(2);
		assertThat(jdbc.sql("select count(*) from screening_episode where user_id = :userId").param("userId", userId)
				.query(Long.class).single()).isOne();
	}

	@Test
	void concurrentDifferentUserClaimsGiveTheSessionOneOwnerAndTheLoserNoCopies() throws Exception {
		var session = createSession();
		submitAnonymous(session, "PHQ9", 1);
		submitAnonymous(session, "GAD7", 1);
		var firstUser = UUID.randomUUID();
		var secondUser = UUID.randomUUID();
		insertProfile(firstUser);
		insertProfile(secondUser);

		var start = new CountDownLatch(1);
		var first = concurrentClaim(start, firstUser, session);
		var second = concurrentClaim(start, secondUser, session);
		start.countDown();
		var results = List.of(first.join(), second.join());

		assertThat(results).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 409);
		var loser = results.get(0).getResponse().getStatus() == 409 ? 0 : 1;
		var loserUser = loser == 0 ? firstUser : secondUser;
		var winnerUser = loser == 0 ? secondUser : firstUser;
		assertThat(json(results.get(loser)).get("code").asText()).isEqualTo("ANONYMOUS_SESSION_ALREADY_CLAIMED");
		assertThat(userSubmissions(winnerUser)).isEqualTo(2);
		assertThat(userSubmissions(loserUser)).isZero();
		assertThat(jdbc.sql("select count(*) from screening_episode where user_id = :userId").param("userId", loserUser)
				.query(Long.class).single()).isZero();
		assertThat(jdbc.sql("select claimed_by_user_id from anonymous_assessment_session where id = :id")
				.param("id", session.id()).query(UUID.class).single()).isEqualTo(winnerUser);
	}

	private CompletableFuture<MvcResult> concurrentClaim(CountDownLatch start, UUID userId, Session session) {
		return CompletableFuture.supplyAsync(() -> {
			try {
				start.await();
				return mvc.perform(claim(userId, session)).andReturn();
			}
			catch (Exception failure) {
				throw new IllegalStateException(failure);
			}
		});
	}

	private Session createSession() throws Exception {
		var created = json(mvc.perform(post("/api/v1/anonymous-assessment-sessions"))
				.andExpect(status().isCreated()).andReturn());
		return new Session(UUID.fromString(created.get("sessionId").asText()), created.get("sessionToken").asText());
	}

	private UUID submitAnonymous(Session session, String instrument, int value) throws Exception {
		var submitted = json(mvc.perform(post("/api/v1/anonymous-assessment-sessions/{sessionId}/assessments",
				session.id()).header("X-Anonymous-Session-Token", session.token())
				.header("Idempotency-Key", "anonymous-" + instrument + "-" + UUID.randomUUID())
				.contentType(MediaType.APPLICATION_JSON).content(body(instrument, value)))
				.andExpect(status().isCreated()).andReturn());
		return UUID.fromString(submitted.get("assessmentId").asText());
	}

	private org.springframework.test.web.servlet.RequestBuilder claim(UUID userId, Session session) {
		return post(CLAIM).with(user(userId)).header("X-Anonymous-Session-Token", session.token())
				.contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":\"" + session.id() + "\"}");
	}

	private long userSubmissions(UUID userId) {
		return jdbc.sql("select count(*) from assessment_submission where user_id = :userId").param("userId", userId)
				.query(Long.class).single();
	}

	private void insertProfile(UUID userId) {
		jdbc.sql("insert into user_profile (account_id, display_name) values (:id, 'Claim test user')")
				.param("id", userId).update();
		jdbc.sql("""
				insert into consent_decision
				(id, user_id, consent_type, policy_version, granted, idempotency_key, request_hash, decided_at)
				values (:id, :userId, 'PRIVACY_POLICY', 'privacy-capstone-v3', true,
				        :key, :requestHash, now())
				""").param("id", UUID.randomUUID()).param("userId", userId)
				.param("key", "claim-consent-" + UUID.randomUUID())
				.param("requestHash", "0".repeat(64)).update();
	}

	private String body(String instrument, int value) {
		var phq9 = "PHQ9".equals(instrument);
		var answers = new StringBuilder();
		for (int index = 1; index <= (phq9 ? 9 : 7); index++) {
			if (index > 1) answers.append(',');
			answers.append("{\"questionId\":\"").append(phq9 ? "14000000" : "13000000")
					.append("-0000-0000-0000-").append(String.format("%012d", index))
					.append("\",\"value\":").append(value).append('}');
		}
		return "{\"questionnaireDefinitionId\":\"" + (phq9 ? PHQ9_DEFINITION : GAD7_DEFINITION)
				+ "\",\"privacyPolicyVersion\":\"privacy-capstone-v3\","
				+ "\"privacyDisclosureAcknowledged\":true,\"answers\":[" + answers + "]}";
	}

	private JsonNode json(MvcResult result) throws Exception {
		return objectMapper.readTree(result.getResponse().getContentAsString());
	}

	private RequestPostProcessor user(UUID userId) {
		return jwt().jwt(token -> token.subject(userId.toString()))
				.authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}

	private record Session(UUID id, String token) {
	}
}
