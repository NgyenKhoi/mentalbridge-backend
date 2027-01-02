package com.mentalbridge.care.consultationbrief;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.care.consent.ConsentService;
import com.mentalbridge.care.shared.ApiException;
import com.mentalbridge.care.support.SupportEvaluationV2Service;

class ConsultationBriefFirstWriteTests {
	private static final Instant NOW = Instant.parse("2026-12-28T03:00:00Z");
	private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
	private final TransactionTemplate transactions = new TransactionTemplate(mock(PlatformTransactionManager.class));
	private final JdbcClient jdbc = mock(JdbcClient.class);
	private final JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
	private final UUID userId = UUID.randomUUID();
	private final UUID appointmentId = UUID.randomUUID();

	@BeforeEach
	void uniqueConstraintRejectsTheInsert() {
		when(jdbc.sql(anyString())).thenReturn(statement);
		doThrow(new SQLExceptionSubclassTranslator().translate("insert", null, new SQLException("synthetic", "23505")))
				.doReturn(0).when(statement).update();
	}

	@Test
	void losingTheFirstDraftSaveReturnsTheVersionMismatch() {
		var appointments = mock(AppointmentContextClient.class);
		when(appointments.get(any(), anyString(), any())).thenReturn(new AppointmentContext(appointmentId, userId,
				UUID.randomUUID(), "CONFIRMED", NOW.plusSeconds(3_600), NOW.plusSeconds(7_200), 1));
		var context = new SupportEvaluationV2Service.ScreeningContext("PHQ9", "DEPRESSIVE_SYMPTOMS", "MILD", "v2",
				"v1", NOW, "policy");
		var supportEvaluations = mock(SupportEvaluationV2Service.class);
		when(supportEvaluations.screeningContext(any(), any())).thenReturn(List.of(context, context));
		var rows = mock(JdbcClient.MappedQuerySpec.class);
		when(rows.optional()).thenReturn(Optional.empty());
		doAnswer(invocation -> rows).when(statement).query(any(RowMapper.class));
		var service = new ConsultationBriefService(appointments, supportEvaluations,
				new ConsultationBriefRepository(jdbc, new ObjectMapper()),
				new ConsultationBriefAiDraftRepository(jdbc, new ObjectMapper()), transactions, clock);

		assertThatThrownBy(() -> service.saveDraft(userId, "synthetic-token", UUID.randomUUID(), appointmentId, null,
				new ConsultationBriefService.SaveDraftCommand("Synthetic situation", UUID.randomUUID(),
						List.of("Synthetic goal"))))
				.isInstanceOfSatisfying(ApiException.class, exception -> {
					assertThat(exception.status()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
					assertThat(exception.code()).isEqualTo("CONSULTATION_BRIEF_VERSION_MISMATCH");
				});
	}

	@Test
	void losingTheSameAiDraftKeyReplaysTheStoredJobWithoutASecondDispatch() throws Exception {
		var winner = UUID.randomUUID();
		var storedFingerprint = new AtomicReference<String>();
		doAnswer(invocation -> {
			storedFingerprint.set(invocation.getArgument(1));
			return statement;
		}).when(statement).param(eq("fingerprint"), any());
		var row = mock(ResultSet.class);
		when(row.getObject("id", UUID.class)).thenReturn(winner);
		when(row.getString("request_fingerprint")).thenAnswer(invocation -> storedFingerprint.get());
		when(row.getString("status")).thenReturn("RUNNING");
		when(row.getTimestamp("created_at")).thenReturn(Timestamp.from(NOW));
		when(row.getTimestamp("updated_at")).thenReturn(Timestamp.from(NOW));
		doAnswer(invocation -> {
			var mapper = invocation.<RowMapper<?>>getArgument(0);
			var rows = mock(JdbcClient.MappedQuerySpec.class);
			when(rows.optional()).thenAnswer(ignored -> storedFingerprint.get() == null ? Optional.empty()
					: Optional.of(mapper.mapRow(row, 0)));
			when(rows.single()).thenAnswer(ignored -> mapper.mapRow(row, 0));
			return rows;
		}).when(statement).query(any(RowMapper.class));
		var worker = mock(ConsultationBriefAiDraftWorker.class);

		var job = aiDrafts(worker).create(userId, "synthetic-token", UUID.randomUUID(), appointmentId, 0,
				"synthetic-key-001");

		assertThat(job.jobId()).isEqualTo(winner);
		verifyNoInteractions(worker);
	}

	@Test
	void duplicateThatIsNotTheIdempotencyKeyKeepsItsOriginalFailure() {
		var none = mock(JdbcClient.MappedQuerySpec.class);
		when(none.optional()).thenReturn(Optional.empty());
		doAnswer(invocation -> none).when(statement).query(any(RowMapper.class));
		var worker = mock(ConsultationBriefAiDraftWorker.class);

		assertThatThrownBy(() -> aiDrafts(worker).create(userId, "synthetic-token", UUID.randomUUID(), appointmentId, 0,
				"synthetic-key-002")).isInstanceOf(DuplicateKeyException.class);
		verifyNoInteractions(worker);
	}

	private ConsultationBriefAiDraftService aiDrafts(ConsultationBriefAiDraftWorker worker) {
		var briefs = mock(ConsultationBriefService.class);
		when(briefs.aiDraftSource(any(), anyString(), any(), any(), anyLong(), any())).thenReturn(
				new ConsultationBriefService.AiDraftSource(UUID.randomUUID(), appointmentId, 0, "Synthetic situation",
						UUID.randomUUID(), List.of(), List.of("Synthetic goal")));
		var consents = mock(ConsentService.class);
		when(consents.authorizeAiContextProcessing(userId)).thenReturn(new ConsentService.AiAuthorizationView(true,
				"GRANTED", "AI_CONTEXT_PROCESSING", "ai-context-processing-capstone-v1", NOW));
		return new ConsultationBriefAiDraftService(briefs, consents, worker,
				new ConsultationBriefAiDraftRepository(jdbc, new ObjectMapper()), transactions, clock);
	}
}
