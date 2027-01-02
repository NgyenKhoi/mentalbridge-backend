package com.mentalbridge.consultation.appointment;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class AppointmentChatRepository {

	private final JdbcClient jdbc;

	AppointmentChatRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<ChatTarget> findChat(UUID conversationId, UUID actorId) {
		return jdbc.sql("""
				select a.id, a.user_account_id, a.specialist_account_id, a.status, a.modality,
				       a.scheduled_start_at, a.scheduled_end_at, a.session_outcome,
				       a.evidence_failure_reason, case when c.appointment_id=a.id or c.state='REVOKED' then c.state else 'AVAILABLE' end as credit_state,
				       exists(select 1 from appointment_chat_evidence e
				              where e.appointment_id=a.id and e.participant_account_id=:actorId
				                and e.evidence_type='CHECK_IN') as participant_checked_in,
				       exists(select 1 from appointment replacement where replacement.replaces_appointment_id=a.id) as was_rescheduled,
				       exists(select 1 from appointment_status_history h
				              where h.appointment_id=a.id and h.to_status='CONFIRMED') as was_confirmed
				from appointment a join service_credit c on c.id=a.service_credit_id where a.id=:id
				""").param("id", conversationId).param("actorId", actorId).query((row, ignored) -> new ChatTarget(
				row.getObject("id", UUID.class), row.getObject("user_account_id", UUID.class),
				row.getObject("specialist_account_id", UUID.class), row.getString("status"),
				AppointmentModality.valueOf(row.getString("modality")),
				row.getTimestamp("scheduled_start_at").toInstant(), row.getTimestamp("scheduled_end_at").toInstant(),
				row.getString("session_outcome"), row.getString("evidence_failure_reason"),
				row.getString("credit_state"), row.getBoolean("participant_checked_in"),
				row.getBoolean("was_rescheduled"), row.getBoolean("was_confirmed")))
				.optional();
	}

	Optional<EvidenceTarget> lockEvidenceTarget(UUID appointmentId) {
		return jdbc.sql("""
				select a.id, a.user_account_id, a.specialist_account_id, a.status, a.modality,
				       a.scheduled_start_at, a.scheduled_end_at, a.session_outcome,
				       a.evidence_failure_reason,
				       exists(select 1 from appointment_status_history h
				              where h.appointment_id=a.id and h.to_status='CONFIRMED') as was_confirmed
				from appointment a where a.id=:id for update
				""").param("id", appointmentId).query((row, ignored) -> new EvidenceTarget(
				row.getObject("id", UUID.class), row.getObject("user_account_id", UUID.class),
				row.getObject("specialist_account_id", UUID.class), row.getString("status"),
				AppointmentModality.valueOf(row.getString("modality")),
				row.getTimestamp("scheduled_start_at").toInstant(), row.getTimestamp("scheduled_end_at").toInstant(),
				row.getString("session_outcome"), row.getString("evidence_failure_reason"),
				row.getBoolean("was_confirmed"))).optional();
	}

	Optional<ExistingEvidence> findEvidence(UUID appointmentId, UUID evidenceId) {
		return jdbc.sql("""
				select participant_account_id, participant_role, evidence_type, interval_started_at,
				       message_id, occurred_at
				from appointment_chat_evidence where appointment_id=:appointmentId and evidence_id=:evidenceId
				""").param("appointmentId", appointmentId).param("evidenceId", evidenceId)
				.query((row, ignored) -> new ExistingEvidence(row.getObject("participant_account_id", UUID.class),
						row.getString("participant_role"), ChatEvidenceRequest.Type.valueOf(row.getString("evidence_type")),
						instant(row, "interval_started_at"), row.getObject("message_id", UUID.class),
						row.getTimestamp("occurred_at").toInstant())).optional();
	}

	void insertEvidence(UUID appointmentId, UUID actorId, String actorRole, ChatEvidenceRequest request,
			Instant receivedAt) {
		jdbc.sql("""
				insert into appointment_chat_evidence (
				    id, appointment_id, evidence_id, participant_account_id, participant_role,
				    evidence_type, interval_started_at, message_id, occurred_at, received_at
				) values (
				    :id, :appointmentId, :evidenceId, :actorId, :actorRole,
				    :type, :intervalStart, :messageId, :occurredAt, :receivedAt
				)
				""").param("id", UUID.randomUUID()).param("appointmentId", appointmentId)
				.param("evidenceId", request.evidenceId()).param("actorId", actorId).param("actorRole", actorRole)
				.param("type", request.type().name()).param("intervalStart", databaseInstant(request.intervalStartedAt()))
				.param("messageId", request.messageId()).param("occurredAt", databaseInstant(request.occurredAt()))
				.param("receivedAt", databaseInstant(receivedAt)).update();
	}

	void markEvidenceFailure(UUID appointmentId, Instant now) {
		jdbc.sql("""
				update appointment set evidence_failure_reason='EVIDENCE_ID_CONFLICT', updated_at=:now,
				version=version+1 where id=:id and session_outcome is null
				""").param("now", databaseInstant(now)).param("id", appointmentId).update();
	}

	void clearEvidenceFailure(UUID appointmentId, Instant now) {
		jdbc.sql("""
				update appointment set evidence_failure_reason=null, updated_at=:now,
				version=version+1 where id=:id and session_outcome is null
				""").param("now", databaseInstant(now)).param("id", appointmentId).update();
	}

	List<UUID> dueEndIds(Instant now, int limit) {
		return jdbc.sql("""
				select id from appointment
				where modality='IN_APP_CHAT' and status in ('CONFIRMED', 'IN_PROGRESS')
				  and scheduled_end_at <= :now
				order by scheduled_end_at, id limit :limit
				""").param("now", databaseInstant(now)).param("limit", limit).query(UUID.class).list();
	}

	List<UUID> dueSettlementIds(Instant now, int limit) {
		return jdbc.sql("""
				select id from appointment
				where modality='IN_APP_CHAT' and status='SESSION_ENDED' and session_outcome is null
				  and scheduled_end_at + interval '5 minutes' <= :now
				order by scheduled_end_at, id limit :limit
				""").param("now", databaseInstant(now)).param("limit", limit).query(UUID.class).list();
	}

	Optional<SettlementTarget> lockSettlementTarget(UUID id) {
		return jdbc.sql("""
				select id, user_account_id, service_credit_id, status, scheduled_start_at, scheduled_end_at,
				       session_outcome, evidence_failure_reason
				from appointment where id=:id and modality='IN_APP_CHAT' for update
				""").param("id", id).query((row, ignored) -> new SettlementTarget(row.getObject("id", UUID.class),
				row.getObject("user_account_id", UUID.class), row.getObject("service_credit_id", UUID.class),
				row.getString("status"), row.getTimestamp("scheduled_start_at").toInstant(),
				row.getTimestamp("scheduled_end_at").toInstant(), row.getString("session_outcome"),
				row.getString("evidence_failure_reason"))).optional();
	}

	void markEvidenceReviewStarted(UUID appointmentId, Instant now) {
		jdbc.sql("""
				update appointment set evidence_review_started_at=coalesce(evidence_review_started_at, :now),
				updated_at=:now, version=version+1 where id=:id and session_outcome is null
				""").param("now", databaseInstant(now)).param("id", appointmentId).update();
	}

	List<ChatSessionCompletionPolicy.Evidence> evidenceBefore(UUID appointmentId, Instant end) {
		return jdbc.sql("""
				select participant_role, evidence_type, interval_started_at, occurred_at
				from appointment_chat_evidence where appointment_id=:id and occurred_at < :end
				order by occurred_at, id
				""").param("id", appointmentId).param("end", databaseInstant(end))
				.query((row, ignored) -> new ChatSessionCompletionPolicy.Evidence(row.getString("participant_role"),
						ChatEvidenceRequest.Type.valueOf(row.getString("evidence_type")),
						instant(row, "interval_started_at"), row.getTimestamp("occurred_at").toInstant())).list();
	}

	private Instant instant(java.sql.ResultSet row, String column) throws java.sql.SQLException {
		var value = row.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}

	private OffsetDateTime databaseInstant(Instant value) {
		return value == null ? null : OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
	}

	record ChatTarget(UUID id, UUID userId, UUID specialistId, String status,
			AppointmentModality modality, Instant scheduledStartAt, Instant scheduledEndAt,
			String sessionOutcome, String evidenceFailureReason, String creditState,
			boolean participantCheckedIn, boolean wasRescheduled, boolean wasConfirmed) { }

	record EvidenceTarget(UUID id, UUID userId, UUID specialistId, String status,
			AppointmentModality modality, Instant start, Instant end, String sessionOutcome,
			String evidenceFailureReason, boolean wasConfirmed) { }

	record ExistingEvidence(UUID actorId, String actorRole, ChatEvidenceRequest.Type type,
			Instant intervalStart, UUID messageId, Instant occurredAt) {
		boolean matches(UUID expectedActorId, String expectedRole, ChatEvidenceRequest request) {
			return actorId.equals(expectedActorId) && actorRole.equals(expectedRole) && type == request.type()
					&& sameInstant(intervalStart, request.intervalStartedAt())
					&& java.util.Objects.equals(messageId, request.messageId())
					&& sameInstant(occurredAt, request.occurredAt());
		}

		private boolean sameInstant(Instant left, Instant right) {
			if (left == null || right == null) return left == right;
			return Duration.between(left, right).abs().compareTo(Duration.ofNanos(1_000)) <= 0;
		}
	}

	record SettlementTarget(UUID id, UUID userId, UUID creditId, String status,
			Instant start, Instant end, String outcome, String evidenceFailureReason) { }
}
