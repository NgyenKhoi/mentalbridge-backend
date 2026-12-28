package com.mentalbridge.care.consultationbrief;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.test.web.servlet.MockMvc;

import com.mentalbridge.care.CareTestProperties;
import com.mentalbridge.care.TestcontainersConfiguration;
import com.mentalbridge.care.consent.ConsentService;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class ConsultationBriefIntegrationTests extends CareTestProperties {

	private static final UUID PHQ9_DEFINITION = UUID.fromString("10000000-0000-0000-0000-000000000004");
	private static final UUID GAD7_DEFINITION = UUID.fromString("10000000-0000-0000-0000-000000000003");

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired PlatformTransactionManager transactionManager;
	@MockitoBean AppointmentContextClient appointments;
	@MockitoBean JournalConsultationBriefDraftHttpClient aiDrafts;
	@MockitoSpyBean ConsentService consents;
	@MockitoSpyBean ConsultationBriefService briefs;

	@Test
	void ownerRequestsEditableAiSuggestionWithExactSourceAndDeletionClearsIt() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		grantAi(fixture.userId());
		doReturn(new ConsultationBriefAiDraftClient.DraftProviderResponse(
				"Work pressure has made it harder to focus this week",
				List.of("Discuss one manageable next step"), "consultation-brief-ai-source-v1",
				"ai-context-processing-capstone-v1", "PLUS", "DEMO", "service-entitlement-v1", 1L,
				"exact-revision-routing-v1", "benchmark-approval-v1", "GEMINI", "gemini-approved",
				"consultation-brief-draft-v1", 1, 12L, 20L, 15L, 1L))
				.when(aiDrafts).draft(anyString(), anyString(), any());

		mvc.perform(put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId())
				.with(user(fixture.userId())).contentType(MediaType.APPLICATION_JSON)
				.content(body(fixture.evaluationId()))).andExpect(status().isOk());
		var accepted = mvc.perform(post("/api/v1/consultation-briefs/{id}/ai-draft-jobs", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"0\"")
				.header("Idempotency-Key", "consultation-ai-draft-001"))
				.andExpect(status().isAccepted())
				.andExpect(jsonPath("$.sourceSetVersion").value("consultation-brief-ai-source-v1"))
				.andReturn();
		var jobId = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
				accepted.getResponse().getContentAsByteArray()).get("jobId").asText();
		awaitJob(jobId, "SUCCEEDED");
		var outgoing = org.mockito.ArgumentCaptor.forClass(ConsultationBriefAiDraftClient.DraftProviderRequest.class);
		verify(aiDrafts).draft(anyString(), anyString(), outgoing.capture());
		var evaluatedAt = jdbc.sql("select evaluated_at from support_evaluation_v2 where id=:id").param("id", fixture.evaluationId())
				.query((rs, row) -> rs.getTimestamp(1).toInstant()).single();
		var sourceScreening = List.of(
				new ConsultationBriefService.ScreeningContext("PHQ9", "DEPRESSIVE_SYMPTOMS", "MILD", "phq9-vi-vn-capstone-v2",
						"phq9-standard-bands-v1", evaluatedAt, "mb-support-routing-capstone-v2"),
				new ConsultationBriefService.ScreeningContext("GAD7", "ANXIETY_SYMPTOMS", "MODERATE", "gad7-vi-vn-adult-v1",
						"gad7-standard-bands-v1", evaluatedAt, "mb-support-routing-capstone-v2"));
		var briefId = jdbc.sql("select id from consultation_brief where appointment_id=:id").param("id", fixture.appointmentId()).query(UUID.class).single();
		assertThat(outgoing.getValue()).isEqualTo(new ConsultationBriefAiDraftClient.DraftProviderRequest(fixture.appointmentId(), briefId,
				0, fixture.evaluationId(), "Work pressure this week", List.of("Discuss a manageable next step"), sourceScreening,
				"consultation-brief-ai-source-v1"));

		mvc.perform(get("/api/v1/consultation-briefs/{id}/ai-draft-jobs/{jobId}",
				fixture.appointmentId(), jobId).with(user(fixture.userId())))
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"))
				.andExpect(jsonPath("$.consultationBriefVersion").value(0))
				.andExpect(jsonPath("$.currentSituation").value("Work pressure has made it harder to focus this week"))
				.andExpect(jsonPath("$.providerApprovalVersion").value("benchmark-approval-v1"))
				.andExpect(jsonPath("$.promptVersion").value("consultation-brief-draft-v1"))
				.andExpect(jsonPath("$.journal").doesNotExist())
				.andExpect(jsonPath("$.assessmentAnswers").doesNotExist());
		mvc.perform(get("/api/v1/consultation-briefs/{id}/ai-draft-jobs/{jobId}",
				fixture.appointmentId(), jobId).with(user(UUID.randomUUID())))
				.andExpect(status().isNotFound());

		mvc.perform(delete("/api/v1/consultation-briefs/{id}", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"0\""))
				.andExpect(status().isNoContent());
		mvc.perform(get("/api/v1/consultation-briefs/{id}/ai-draft-jobs/{jobId}",
				fixture.appointmentId(), jobId).with(user(fixture.userId())))
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FAILED"))
				.andExpect(jsonPath("$.terminalReason").value("SOURCE_DELETED"))
				.andExpect(jsonPath("$.currentSituation").isEmpty())
				.andExpect(jsonPath("$.userGoals").isEmpty());
	}

	@Test
	void chatConsentAloneCannotReadSourcesOrEnqueueAnAiBrief() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		consents.record(fixture.userId(), "synthetic-brief-chat-only", new ConsentService.DecisionCommand("AI_PROCESSING", "ai-processing-capstone-v2", true));
		mvc.perform(post("/api/v1/consultation-briefs/{id}/ai-draft-jobs", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"0\"").header("Idempotency-Key", "synthetic-brief-context-required"))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AI_CONTEXT_CONSENT_REQUIRED"));
		verify(aiDrafts, never()).draft(anyString(), anyString(), any());
		assertThat(jdbc.sql("select count(*) from consultation_brief_ai_draft_job where user_id=:owner").param("owner", fixture.userId()).query(Long.class).single()).isZero();
	}

	@Test
	void unavailableContextAuthorityCannotReadSourcesOrEnqueueAnAiBrief() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		doThrow(new CannotCreateTransactionException("synthetic unavailable database"))
				.when(consents).authorizeAiContextProcessing(fixture.userId());
		mvc.perform(post("/api/v1/consultation-briefs/{id}/ai-draft-jobs", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"0\"").header("Idempotency-Key", "synthetic-brief-consent-unavailable"))
				.andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("CONSENT_UNAVAILABLE"));
		verify(aiDrafts, never()).draft(anyString(), anyString(), any());
		assertThat(jdbc.sql("select count(*) from consultation_brief_ai_draft_job where user_id=:owner").param("owner", fixture.userId()).query(Long.class).single()).isZero();
	}

	@Test
	void withdrawalCommittedDuringAppointmentLookupBlocksSourceProjectionAndJobInsert() throws Exception {
		for (var withdrawn : List.of(
				new ConsentService.DecisionCommand("AI_CONTEXT_PROCESSING", "ai-context-processing-capstone-v1", false),
				new ConsentService.DecisionCommand("AI_PROCESSING", "ai-processing-capstone-v2", false))) {
			var fixture = fixture(Instant.now().plusSeconds(3_600));
			grantAi(fixture.userId());
			mvc.perform(put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId()).with(user(fixture.userId()))
					.contentType(MediaType.APPLICATION_JSON).content(body(fixture.evaluationId()))).andExpect(status().isOk());
			doAnswer(invocation -> {
				consents.record(fixture.userId(), "synthetic-brief-withdraw-" + UUID.randomUUID(), withdrawn);
				return new AppointmentContext(fixture.appointmentId(), fixture.userId(), fixture.specialistId(),
						"CONFIRMED", fixture.startAt(), fixture.startAt().plusSeconds(3_600), 1);
			}).when(appointments).get(any(), anyString(), any());
			var projected = new java.util.ArrayList<Object>();
			doAnswer(invocation -> {
				var source = invocation.callRealMethod();
				projected.add(source);
				return source;
			}).when(briefs).aiDraftSource(any(), anyString(), any(), any(), anyLong(), any());
			mvc.perform(post("/api/v1/consultation-briefs/{id}/ai-draft-jobs", fixture.appointmentId())
					.with(user(fixture.userId())).header("If-Match", "\"0\"")
					.header("Idempotency-Key", "synthetic-brief-lookup-" + withdrawn.consentType()))
					.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AI_CONTEXT_CONSENT_REQUIRED"));
			assertThat(projected).isEmpty();
			verify(consents, times(2)).authorizeAiContextProcessing(fixture.userId());
			verify(aiDrafts, never()).draft(anyString(), anyString(), any());
			assertThat(jdbc.sql("select count(*) from consultation_brief_ai_draft_job where user_id=:owner")
					.param("owner", fixture.userId()).query(Long.class).single()).isZero();
		}
	}

	@Test
	void contextWithdrawalAfterFirstAttemptStopsRetryAndLeavesNoSuggestion() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		grantAi(fixture.userId());
		doAnswer(invocation -> {
			consents.record(fixture.userId(), "synthetic-brief-revoke-context", new ConsentService.DecisionCommand(
					"AI_CONTEXT_PROCESSING", "ai-context-processing-capstone-v1", false));
			throw new IllegalStateException("synthetic provider unavailable");
		}).when(aiDrafts).draft(anyString(), anyString(), any());
		mvc.perform(put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId()).with(user(fixture.userId()))
				.contentType(MediaType.APPLICATION_JSON).content(body(fixture.evaluationId()))).andExpect(status().isOk());
		var accepted = mvc.perform(post("/api/v1/consultation-briefs/{id}/ai-draft-jobs", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"0\"").header("Idempotency-Key", "synthetic-brief-retry-revoked"))
				.andExpect(status().isAccepted()).andReturn();
		var jobId = new com.fasterxml.jackson.databind.ObjectMapper().readTree(accepted.getResponse().getContentAsByteArray()).get("jobId").asText();
		awaitJob(jobId, "FAILED");
		verify(aiDrafts).draft(anyString(), anyString(), any());
		mvc.perform(get("/api/v1/consultation-briefs/{id}/ai-draft-jobs/{jobId}", fixture.appointmentId(), jobId).with(user(fixture.userId())))
				.andExpect(status().isOk()).andExpect(jsonPath("$.terminalReason").value("CONSENT_REQUIRED"))
				.andExpect(jsonPath("$.attemptCount").value(1)).andExpect(jsonPath("$.currentSituation").isEmpty());
	}

	@Test
	void jobLostByARestartFailsOnReadAndReplayWhileARecentJobStaysRunning() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		grantAi(fixture.userId());
		doThrow(new IllegalStateException("synthetic provider unavailable"))
				.when(aiDrafts).draft(anyString(), anyString(), any());
		mvc.perform(put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId()).with(user(fixture.userId()))
				.contentType(MediaType.APPLICATION_JSON).content(body(fixture.evaluationId()))).andExpect(status().isOk());
		var create = post("/api/v1/consultation-briefs/{id}/ai-draft-jobs", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"0\"").header("Idempotency-Key", "synthetic-brief-lost-job");
		var accepted = mvc.perform(create).andExpect(status().isAccepted()).andReturn();
		var jobId = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
				accepted.getResponse().getContentAsByteArray()).get("jobId").asText();
		awaitJob(jobId, "FAILED");
		var read = get("/api/v1/consultation-briefs/{id}/ai-draft-jobs/{jobId}", fixture.appointmentId(), jobId)
				.with(user(fixture.userId()));

		runningSince(jobId, Instant.now().minusSeconds(60));
		mvc.perform(read).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RUNNING"));
		runningSince(jobId, Instant.now().minusSeconds(600));
		mvc.perform(read).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FAILED"))
				.andExpect(jsonPath("$.terminalReason").value("PROVIDER_UNAVAILABLE"))
				.andExpect(jsonPath("$.completedAt").isNotEmpty());
		runningSince(jobId, Instant.now().minusSeconds(600));
		mvc.perform(create).andExpect(status().isAccepted()).andExpect(jsonPath("$.jobId").value(jobId))
				.andExpect(jsonPath("$.status").value("FAILED"));
	}

	@Test
	void ownerApprovesExactSnapshotAndRevocationBlocksFutureSpecialistReads() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));

		mvc.perform(put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId())
				.with(user(fixture.userId())).contentType(MediaType.APPLICATION_JSON)
				.content(body(fixture.evaluationId())))
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRAFT"))
				.andExpect(jsonPath("$.screeningContext.length()").value(2))
				.andExpect(jsonPath("$.version").value(0));
		mvc.perform(post("/api/v1/consultation-briefs/{id}/approve", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"0\""))
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"))
				.andExpect(jsonPath("$.sharingStatus").value("ACTIVE"))
				.andExpect(jsonPath("$.approvedSnapshotId").isNotEmpty())
				.andExpect(jsonPath("$.version").value(1));
		mvc.perform(post("/api/v1/consultation-briefs/{id}/approve", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"1\""))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("CONSULTATION_BRIEF_DRAFT_REQUIRED"));
		mvc.perform(get("/api/v1/specialist/consultation-briefs/{id}", fixture.appointmentId())
				.with(specialist(fixture.specialistId())))
				.andExpect(status().isOk()).andExpect(jsonPath("$.currentSituation").value("Work pressure this week"))
				.andExpect(jsonPath("$.userGoals[0]").value("Discuss a manageable next step"))
				.andExpect(jsonPath("$.snapshotVersion").value(1))
				.andExpect(jsonPath("$.sourceType").value("CONSULTATION_BRIEF"))
				.andExpect(jsonPath("$.accessStartAt").exists())
				.andExpect(jsonPath("$.accessEndAt").exists())
				.andExpect(jsonPath("$.assessmentAnswers").doesNotExist())
				.andExpect(jsonPath("$.diagnosis").doesNotExist());
		mvc.perform(post("/api/v1/consultation-briefs/{id}/revoke", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"1\""))
				.andExpect(status().isOk()).andExpect(jsonPath("$.sharingStatus").value("REVOKED"))
				.andExpect(jsonPath("$.version").value(2));
		mvc.perform(get("/api/v1/specialist/consultation-briefs/{id}", fixture.appointmentId())
				.with(specialist(fixture.specialistId())))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("CONSULTATION_BRIEF_ACCESS_DENIED"));

		assertThat(auditCount(fixture.appointmentId(), "READ", "ALLOWED")).isOne();
		assertThat(auditCount(fixture.appointmentId(), "READ", "DENIED")).isOne();
	}

	@Test
	void continuityListUsesOnlyAuthoritativeRelationshipsAndReturnsNoPrivateContent() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		createAndApprove(fixture);
		var storedSchedule = jdbc.sql("""
				select appointment_start_at, appointment_end_at, appointment_version
				from consultation_brief where appointment_id=:appointmentId
				""").param("appointmentId", fixture.appointmentId())
				.query((rs, row) -> new AppointmentSchedule(
						rs.getTimestamp("appointment_start_at").toInstant(),
						rs.getTimestamp("appointment_end_at").toInstant(),
						rs.getLong("appointment_version"))).single();
		doReturn(new SpecialistClientRelationshipProjection(List.of(
				new SpecialistClientRelationshipProjection.Item(fixture.appointmentId(), fixture.userId(),
						"CONFIRMED", "IN_APP_CHAT", storedSchedule.startAt(), storedSchedule.endAt(),
						storedSchedule.version())),
				1, Instant.now(), Instant.now().minusSeconds(90L * 24 * 3_600),
				"specialist-client-continuity-v1"))
				.when(appointments).clientRelationships(anyString(), any());

		mvc.perform(get("/api/v1/specialist/client-continuity")
				.with(specialist(fixture.specialistId())))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.count").value(1))
				.andExpect(jsonPath("$.items[0].userDisplayName").value("Consultation brief user"))
				.andExpect(jsonPath("$.items[0].briefAccessState").value("AVAILABLE"))
				.andExpect(jsonPath("$.items[0].briefSnapshotVersion").value(1))
				.andExpect(jsonPath("$.items[0].currentSituation").doesNotExist())
				.andExpect(jsonPath("$.items[0].assessmentAnswers").doesNotExist())
				.andExpect(jsonPath("$.items[0].journal").doesNotExist());

		mvc.perform(post("/api/v1/consultation-briefs/{id}/revoke", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"1\""))
				.andExpect(status().isOk());
		mvc.perform(get("/api/v1/specialist/client-continuity")
				.with(specialist(fixture.specialistId())))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items[0].briefAccessState").value("REVOKED"));

		assertThat(jdbc.sql("""
				select count(*) from consultation_brief_audit
				where appointment_id=:appointmentId and reason_code='CONTINUITY_LIST_READ'
				""").param("appointmentId", fixture.appointmentId()).query(Long.class).single()).isEqualTo(2);
	}

	@Test
	void continuityListKeepsTheBriefAvailableAfterTheSessionStartsAndStaleAfterAReschedule() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		createAndApprove(fixture);
		var stored = jdbc.sql("""
				select appointment_start_at, appointment_end_at, appointment_version
				from consultation_brief where appointment_id=:appointmentId
				""").param("appointmentId", fixture.appointmentId())
				.query((rs, row) -> new AppointmentSchedule(
						rs.getTimestamp("appointment_start_at").toInstant(),
						rs.getTimestamp("appointment_end_at").toInstant(),
						rs.getLong("appointment_version"))).single();

		for (var expected : List.of("AVAILABLE", "STALE")) {
			var shift = expected.equals("STALE") ? 3_600 : 0;
			doReturn(new SpecialistClientRelationshipProjection(List.of(
					new SpecialistClientRelationshipProjection.Item(fixture.appointmentId(), fixture.userId(),
							"IN_PROGRESS", "IN_APP_CHAT", stored.startAt().plusSeconds(shift),
							stored.endAt().plusSeconds(shift), stored.version() + 1)),
					1, Instant.now(), Instant.now().minusSeconds(90L * 24 * 3_600),
					"specialist-client-continuity-v1"))
					.when(appointments).clientRelationships(anyString(), any());
			mvc.perform(get("/api/v1/specialist/client-continuity").with(specialist(fixture.specialistId())))
					.andExpect(status().isOk()).andExpect(jsonPath("$.items[0].briefAccessState").value(expected));
		}
	}

	@Test
	void approvedBriefIsReadableAtOnceAndDeletionFailsClosedWithoutLeakingDraftContent() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(172_800));
		createAndApprove(fixture);

		mvc.perform(get("/api/v1/specialist/consultation-briefs/{id}", fixture.appointmentId())
				.with(specialist(fixture.specialistId())))
				.andExpect(status().isOk());
		mvc.perform(delete("/api/v1/consultation-briefs/{id}", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"1\""))
				.andExpect(status().isNoContent());
		mvc.perform(get("/api/v1/consultation-briefs/{id}", fixture.appointmentId())
				.with(user(fixture.userId())))
				.andExpect(status().isNotFound());

		var deleted = jdbc.sql("""
				select b.current_situation is null and b.support_evaluation_id is null and b.user_goals is null
				 and s.current_situation is null and s.support_evaluation_id is null
				 and s.screening_context is null and s.user_goals is null and s.deleted_at is not null
				from consultation_brief b
				join consultation_brief_snapshot s on s.brief_id=b.id
				where b.appointment_id=:id
				""").param("id", fixture.appointmentId()).query(Boolean.class).single();
		assertThat(deleted).isTrue();
	}

	@Test
	void expiredWindowAndDeletedScreeningSourceFailClosed() throws Exception {
		var expired = fixture(Instant.now().plusSeconds(3_600));
		createAndApprove(expired);
		jdbc.sql("""
				update consultation_brief_grant
				set access_start_at=now() - interval '2 hours', access_end_at=now() - interval '1 hour'
				where appointment_id=:appointmentId
				""").param("appointmentId", expired.appointmentId()).update();
		mvc.perform(get("/api/v1/specialist/consultation-briefs/{id}", expired.appointmentId())
				.with(specialist(expired.specialistId())))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("CONSULTATION_BRIEF_ACCESS_EXPIRED"));

		var deletedSource = fixture(Instant.now().plusSeconds(3_600));
		createAndApprove(deletedSource);
		jdbc.sql("delete from support_evaluation_v2_domain where support_evaluation_id=:evaluationId")
				.param("evaluationId", deletedSource.evaluationId()).update();
		mvc.perform(get("/api/v1/specialist/consultation-briefs/{id}", deletedSource.appointmentId())
				.with(specialist(deletedSource.specialistId())))
				.andExpect(status().isGone())
				.andExpect(jsonPath("$.code").value("CONSULTATION_BRIEF_UNAVAILABLE"));
		assertThat(auditCount(deletedSource.appointmentId(), "READ", "DENIED")).isOne();
	}

	@Test
	void wrongActorAndStaleVersionCannotChangeOrReadTheBrief() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		mvc.perform(put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId())
				.with(user(fixture.userId())).contentType(MediaType.APPLICATION_JSON)
				.content(body(fixture.evaluationId()))).andExpect(status().isOk());

		mvc.perform(post("/api/v1/consultation-briefs/{id}/approve", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"9\""))
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("CONSULTATION_BRIEF_VERSION_MISMATCH"));
		mvc.perform(get("/api/v1/specialist/consultation-briefs/{id}", fixture.appointmentId())
				.with(specialist(UUID.randomUUID())))
				.andExpect(status().isNotFound());
		assertThat(auditCount(fixture.appointmentId(), "READ", "DENIED")).isOne();
	}

	@Test
	void rescheduledAppointmentInvalidatesThePreviouslyApprovedGrant() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		createAndApprove(fixture);
		var rescheduledStart = fixture.startAt().plusSeconds(3_600);
		doReturn(new AppointmentContext(fixture.appointmentId(), fixture.userId(), fixture.specialistId(),
				"CONFIRMED", rescheduledStart, rescheduledStart.plusSeconds(3_600), 2))
				.when(appointments).get(any(), anyString(), any());

		mvc.perform(get("/api/v1/specialist/consultation-briefs/{id}", fixture.appointmentId())
				.with(specialist(fixture.specialistId())))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("CONSULTATION_BRIEF_APPOINTMENT_CHANGED"));
		assertThat(auditCount(fixture.appointmentId(), "READ", "DENIED")).isOne();
	}

	@Test
	void missingVersionIsRejectedAndApprovalAfterAppointmentStartIsAllowed() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		mvc.perform(put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId())
				.with(user(fixture.userId())).contentType(MediaType.APPLICATION_JSON)
				.content(body(fixture.evaluationId()))).andExpect(status().isOk());
		mvc.perform(post("/api/v1/consultation-briefs/{id}/approve", fixture.appointmentId())
				.with(user(fixture.userId())))
				.andExpect(status().isPreconditionRequired())
				.andExpect(jsonPath("$.code").value("CONSULTATION_BRIEF_VERSION_REQUIRED"));

		var startedAt = Instant.now().minusSeconds(60);
		doReturn(new AppointmentContext(fixture.appointmentId(), fixture.userId(), fixture.specialistId(),
				"IN_PROGRESS", startedAt, startedAt.plusSeconds(3_600), 2))
				.when(appointments).get(any(), anyString(), any());
		mvc.perform(put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"0\"").contentType(MediaType.APPLICATION_JSON)
				.content(body(fixture.evaluationId()))).andExpect(status().isOk());
		mvc.perform(post("/api/v1/consultation-briefs/{id}/approve", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"1\""))
				.andExpect(status().isOk());
		mvc.perform(get("/api/v1/specialist/consultation-briefs/{id}", fixture.appointmentId())
				.with(specialist(fixture.specialistId())))
				.andExpect(status().isOk());
	}

	@Test
	void concurrentReadAndRevokeSerializeAndAllLaterReadsAreDenied() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		createAndApprove(fixture);
		var start = new CountDownLatch(1);
		var executor = Executors.newFixedThreadPool(2);
		try {
			var read = executor.submit(() -> {
				start.await();
				return mvc.perform(get("/api/v1/specialist/consultation-briefs/{id}", fixture.appointmentId())
						.with(specialist(fixture.specialistId()))).andReturn().getResponse().getStatus();
			});
			var revoke = executor.submit(() -> {
				start.await();
				return mvc.perform(post("/api/v1/consultation-briefs/{id}/revoke", fixture.appointmentId())
						.with(user(fixture.userId())).header("If-Match", "\"1\""))
						.andReturn().getResponse().getStatus();
			});
			start.countDown();
			assertThat(revoke.get(10, TimeUnit.SECONDS)).isEqualTo(200);
			assertThat(read.get(10, TimeUnit.SECONDS)).isIn(200, 403);
		}
		finally {
			executor.shutdownNow();
		}

		mvc.perform(get("/api/v1/specialist/consultation-briefs/{id}", fixture.appointmentId())
				.with(specialist(fixture.specialistId())))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("CONSULTATION_BRIEF_ACCESS_DENIED"));
		assertThat(auditCount(fixture.appointmentId(), "READ", "ALLOWED")).isLessThanOrEqualTo(1);
		assertThat(auditCount(fixture.appointmentId(), "READ", "DENIED")).isGreaterThanOrEqualTo(1);
	}

	@Test
	void firstDraftSaveThatLosesToAConcurrentSaveReturnsVersionMismatch() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		var executor = Executors.newSingleThreadExecutor();
		var transaction = transactionManager.getTransaction(new DefaultTransactionDefinition());
		try {
			jdbc.sql("""
					insert into consultation_brief (
					 id,appointment_id,user_id,specialist_id,appointment_start_at,appointment_end_at,
					 appointment_version,status,current_situation,support_evaluation_id,user_goals,
					 version,created_at,updated_at
					) values (:id,:appointmentId,:userId,:specialistId,now(),now() + interval '1 hour',1,
					 'DRAFT','Winning draft',:evaluationId,cast('["Winning goal"]' as jsonb),0,now(),now())
					""").param("id", UUID.randomUUID()).param("appointmentId", fixture.appointmentId())
					.param("userId", fixture.userId()).param("specialistId", fixture.specialistId())
					.param("evaluationId", fixture.evaluationId()).update();
			var losing = executor.submit(() -> mvc.perform(
					put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId())
							.with(user(fixture.userId())).contentType(MediaType.APPLICATION_JSON)
							.content(body(fixture.evaluationId()))).andReturn().getResponse());
			awaitBlockedInsert();
			transactionManager.commit(transaction);
			var response = losing.get(10, TimeUnit.SECONDS);
			assertThat(response.getStatus()).isEqualTo(412);
			assertThat(response.getContentAsString()).contains("CONSULTATION_BRIEF_VERSION_MISMATCH");
		}
		finally {
			if (!transaction.isCompleted()) transactionManager.rollback(transaction);
			executor.shutdownNow();
		}
		assertThat(jdbc.sql("select current_situation from consultation_brief where appointment_id=:id")
				.param("id", fixture.appointmentId()).query(String.class).single()).isEqualTo("Winning draft");
	}

	@Test
	void simultaneousAiDraftRequestsWithOneKeyReturnTheSameJob() throws Exception {
		var fixture = fixture(Instant.now().plusSeconds(3_600));
		grantAi(fixture.userId());
		doThrow(new IllegalStateException("synthetic provider unavailable"))
				.when(aiDrafts).draft(anyString(), anyString(), any());
		mvc.perform(put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId()).with(user(fixture.userId()))
				.contentType(MediaType.APPLICATION_JSON).content(body(fixture.evaluationId()))).andExpect(status().isOk());
		var bothResolved = new CyclicBarrier(2);
		doAnswer(invocation -> {
			var source = invocation.callRealMethod();
			bothResolved.await(10, TimeUnit.SECONDS);
			return source;
		}).when(briefs).aiDraftSource(any(), anyString(), any(), any(), anyLong(), any());
		var executor = Executors.newFixedThreadPool(2);
		try {
			java.util.concurrent.Callable<String> request = () -> {
				var response = mvc.perform(post("/api/v1/consultation-briefs/{id}/ai-draft-jobs", fixture.appointmentId())
						.with(user(fixture.userId())).header("If-Match", "\"0\"")
						.header("Idempotency-Key", "synthetic-brief-same-key")).andReturn().getResponse();
				assertThat(response.getStatus()).isEqualTo(202);
				return new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getContentAsByteArray())
						.get("jobId").asText();
			};
			var first = executor.submit(request);
			var second = executor.submit(request);
			assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(second.get(20, TimeUnit.SECONDS));
			awaitJob(first.get(), "FAILED");
		}
		finally {
			executor.shutdownNow();
		}
	}

	private void awaitBlockedInsert() throws InterruptedException {
		for (int attempt = 0; attempt < 250; attempt++) {
			if (jdbc.sql("select exists (select 1 from pg_locks where not granted)").query(Boolean.class).single()) return;
			Thread.sleep(20);
		}
		throw new AssertionError("The concurrent insert did not wait for the uncommitted row");
	}

	private void createAndApprove(Fixture fixture) throws Exception {
		mvc.perform(put("/api/v1/consultation-briefs/{id}/draft", fixture.appointmentId())
				.with(user(fixture.userId())).contentType(MediaType.APPLICATION_JSON)
				.content(body(fixture.evaluationId()))).andExpect(status().isOk());
		mvc.perform(post("/api/v1/consultation-briefs/{id}/approve", fixture.appointmentId())
				.with(user(fixture.userId())).header("If-Match", "\"0\""))
				.andExpect(status().isOk());
	}

	private Fixture fixture(Instant startAt) {
		var userId = UUID.randomUUID();
		var specialistId = UUID.randomUUID();
		var appointmentId = UUID.randomUUID();
		jdbc.sql("insert into user_profile (account_id,display_name) values (:id,'Consultation brief user')")
				.param("id", userId).update();
		var phq9 = assessment(userId, PHQ9_DEFINITION);
		var gad7 = assessment(userId, GAD7_DEFINITION);
		var evaluationId = UUID.randomUUID();
		jdbc.sql("""
				insert into support_evaluation_v2
				 (id,user_id,phq9_assessment_id,gad7_assessment_id,policy_version,evaluated_at)
				values (:id,:userId,:phq9,:gad7,'mb-support-routing-capstone-v2',now())
				""").param("id", evaluationId).param("userId", userId).param("phq9", phq9).param("gad7", gad7).update();
		domain(evaluationId, phq9, PHQ9_DEFINITION, (short) 1, "PHQ9", "DEPRESSIVE_SYMPTOMS",
				"phq9-vi-vn-capstone-v2", "MILD", "PHQ9_LEVEL_MILD");
		domain(evaluationId, gad7, GAD7_DEFINITION, (short) 2, "GAD7", "ANXIETY_SYMPTOMS",
				"gad7-vi-vn-adult-v1", "MODERATE", "GAD7_LEVEL_MODERATE");
		doAnswer(invocation -> {
			var actorToken = invocation.getArgument(1, String.class);
			var actorUser = actorToken.contains("user");
			var actorSpecialist = actorToken.contains("specialist");
			if (!actorUser && !actorSpecialist) throw new com.mentalbridge.care.shared.ApiException(
					org.springframework.http.HttpStatus.NOT_FOUND, "APPOINTMENT_NOT_FOUND", "The appointment was not found");
			return new AppointmentContext(appointmentId, userId, specialistId, "CONFIRMED", startAt,
					startAt.plusSeconds(3_600), 1);
		}).when(appointments).get(any(), anyString(), any());
		return new Fixture(appointmentId, userId, specialistId, evaluationId, startAt);
	}

	private void grantAi(UUID userId) {
		jdbc.sql("""
				insert into consent_decision
				 (id,user_id,consent_type,policy_version,granted,idempotency_key,request_hash,decided_at)
				values (:id,:userId,'AI_PROCESSING','ai-processing-capstone-v2',true,:key,:hash,now())
				""").param("id", UUID.randomUUID()).param("userId", userId)
				.param("key", "consultation-ai-consent-" + UUID.randomUUID())
				.param("hash", "a".repeat(64)).update();
		consents.record(userId, "synthetic-brief-context-" + UUID.randomUUID(), new ConsentService.DecisionCommand(
				"AI_CONTEXT_PROCESSING", "ai-context-processing-capstone-v1", true));
	}

	private void runningSince(String jobId, Instant updatedAt) {
		jdbc.sql("""
				update consultation_brief_ai_draft_job
				set status='RUNNING',terminal_reason=null,completed_at=null,updated_at=:updatedAt where id=:id
				""").param("updatedAt", java.sql.Timestamp.from(updatedAt)).param("id", UUID.fromString(jobId)).update();
	}

	private void awaitJob(String jobId, String expected) throws InterruptedException {
		for (int attempt = 0; attempt < 100; attempt++) {
			var status = jdbc.sql("select status from consultation_brief_ai_draft_job where id=:id")
					.param("id", UUID.fromString(jobId)).query(String.class).single();
			if (status.equals(expected)) return;
			Thread.sleep(20);
		}
		throw new AssertionError("AI draft job did not reach " + expected);
	}

	private UUID assessment(UUID userId, UUID definitionId) {
		var id = UUID.randomUUID();
		jdbc.sql("""
				insert into assessment_submission
				 (id,user_id,definition_id,idempotency_key,request_hash,privacy_policy_version,submitted_at)
				values (:id,:userId,:definitionId,:key,:hash,'privacy-capstone-v3',now())
				""").param("id", id).param("userId", userId).param("definitionId", definitionId)
				.param("key", "consultation-brief-" + UUID.randomUUID()).param("hash", "0".repeat(64)).update();
		return id;
	}

	private void domain(UUID evaluationId, UUID assessmentId, UUID definitionId, short ordinal,
			String instrument, String domain, String questionnaireVersion, String screeningLevel, String reason) {
		jdbc.sql("""
				insert into support_evaluation_v2_domain
				 (id,support_evaluation_id,ordinal,assessment_id,definition_id,instrument,domain,
				  questionnaire_version,scoring_version,screening_level,support_pathway,reason_code)
				values (:id,:evaluationId,:ordinal,:assessmentId,:definitionId,:instrument,:domain,
				 :questionnaireVersion,:scoringVersion,:screeningLevel,:pathway,:reason)
				""").param("id", UUID.randomUUID()).param("evaluationId", evaluationId).param("ordinal", ordinal)
				.param("assessmentId", assessmentId).param("definitionId", definitionId).param("instrument", instrument)
				.param("domain", domain).param("questionnaireVersion", questionnaireVersion)
				.param("scoringVersion", instrument.equals("PHQ9") ? "phq9-standard-bands-v1" : "gad7-standard-bands-v1")
				.param("screeningLevel", screeningLevel).param("pathway", screeningLevel.equals("MILD")
						? "SELF_GUIDED_SUPPORT" : "PROFESSIONAL_SUPPORT_RECOMMENDED")
				.param("reason", reason).update();
	}

	private String body(UUID evaluationId) {
		return """
				{"currentSituation":"Work pressure this week","supportEvaluationId":"%s",
				 "userGoals":["Discuss a manageable next step"]}
				""".formatted(evaluationId);
	}

	private long auditCount(UUID appointmentId, String action, String outcome) {
		return jdbc.sql("""
				select count(*) from consultation_brief_audit
				where appointment_id=:appointmentId and action=:action and outcome=:outcome
				""").param("appointmentId", appointmentId).param("action", action).param("outcome", outcome)
				.query(Long.class).single();
	}

	private org.springframework.test.web.servlet.request.RequestPostProcessor user(UUID id) {
		return jwt().jwt(token -> token.subject(id.toString()).tokenValue("synthetic-user-token"))
				.authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}

	private org.springframework.test.web.servlet.request.RequestPostProcessor specialist(UUID id) {
		return jwt().jwt(token -> token.subject(id.toString()).tokenValue("synthetic-specialist-token"))
				.authorities(new SimpleGrantedAuthority("ROLE_SPECIALIST"));
	}

	private record Fixture(UUID appointmentId, UUID userId, UUID specialistId, UUID evaluationId,
			Instant startAt) { }
	private record AppointmentSchedule(Instant startAt, Instant endAt, long version) { }
}
