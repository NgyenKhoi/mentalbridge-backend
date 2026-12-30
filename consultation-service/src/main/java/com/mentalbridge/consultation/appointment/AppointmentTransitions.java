package com.mentalbridge.consultation.appointment;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class AppointmentTransitions {

	private final JdbcClient jdbc;
	private final AppointmentStatusOutbox outbox;

	public AppointmentTransitions(JdbcClient jdbc, AppointmentStatusOutbox outbox) {
		this.jdbc = jdbc;
		this.outbox = outbox;
	}

	void expire(UUID id, long version, String reason, Instant now) {
		jdbc.sql("""
				update appointment set status='EXPIRED', decided_at=:now, decision_reason=:reason,
				updated_at=:now, version=version+1
				where id=:id and status='REQUESTED' and version=:version
				""").param("now", database(now)).param("reason", reason).param("id", id)
				.param("version", version).update();
	}

	void decide(UUID id, long version, String nextStatus, String reason, Instant now) {
		jdbc.sql("""
				update appointment set status=:status, decided_at=:now, decision_reason=:reason,
				updated_at=:now, version=version+1
				where id=:id and status='REQUESTED' and version=:version
				""").param("status", nextStatus).param("now", database(now)).param("reason", reason)
				.param("id", id).param("version", version).update();
	}

	void cancelByUser(UUID id, long version, UUID userId, String reason, String outcome, Instant now) {
		jdbc.sql("""
				update appointment
				set status='CANCELLED', cancelled_at=:now, cancelled_by=:userId,
				    cancellation_reason=:reason, cancellation_credit_outcome=:outcome,
				    updated_at=:now, version=version+1
				where id=:id and version=:version
				""").param("now", database(now)).param("userId", userId).param("reason", reason)
				.param("outcome", outcome).param("id", id).param("version", version).update();
	}

	public int cancelForSubscription(UUID id, UUID actorId, String reason, Instant now) {
		return jdbc.sql("""
				update appointment set status='CANCELLED', cancelled_at=:now, cancelled_by=:actorId,
				 cancellation_reason=:reason, cancellation_credit_outcome='REVOKED', updated_at=:now,
				 version=version+1 where id=:id and status in ('REQUESTED','CONFIRMED')
				""").param("now", database(now)).param("actorId", actorId).param("reason", reason)
				.param("id", id).update();
	}

	public int cancelForSpecialistSuspension(UUID id, String reason, UUID cancelledBy, Instant now) {
		return jdbc.sql("""
				update appointment set status='CANCELLED', cancellation_reason=:reason,
				cancelled_at=:now, cancelled_by=:cancelledBy, cancellation_credit_outcome='RELEASED',
				updated_at=:now, version=version+1
				where id=:appointmentId and status in ('REQUESTED', 'CONFIRMED')
				""").param("reason", reason).param("now", database(now))
				.param("cancelledBy", cancelledBy)
				.param("appointmentId", id).update();
	}

	public int cancelForDisabledUser(UUID id, UUID userId, Instant now) {
		return jdbc.sql("""
				update appointment set status='CANCELLED', cancellation_reason='USER_CANCELLED',
				cancelled_at=:now, cancelled_by=:userId, cancellation_credit_outcome='RELEASED',
				updated_at=:now, version=version+1
				where id=:appointmentId and status in ('REQUESTED', 'CONFIRMED')
				""").param("now", database(now)).param("userId", userId)
				.param("appointmentId", id).update();
	}

	void startChatSession(UUID id, Instant now) {
		var started = jdbc.sql("""
				update appointment set status='IN_PROGRESS', updated_at=:now, version=version+1
				where id=:id and status='CONFIRMED'
				""").param("now", database(now)).param("id", id).update();
		jdbc.sql("""
				insert into appointment_status_history (
				    id, appointment_id, from_status, to_status, changed_by, reason, idempotency_key, changed_at
				) values (:eventId, :id, 'CONFIRMED', 'IN_PROGRESS', null,
				          'SESSION_ACTIVITY_OBSERVED', :key, :now)
				on conflict (appointment_id, idempotency_key) where idempotency_key is not null do nothing
				""").param("eventId", UUID.randomUUID()).param("id", id)
				.param("key", "session-start:" + id).param("now", database(now)).update();
		if (started == 1) outbox.record(id, UUID.randomUUID(), now);
	}

	void endChatSession(UUID id, String fromStatus, String policyVersion, Instant now) {
		var ended = jdbc.sql("""
				update appointment set status='SESSION_ENDED', session_policy_version=:policy,
				       session_ended_at=:now, updated_at=:now, version=version+1
				where id=:id and status in ('CONFIRMED', 'IN_PROGRESS')
				""").param("policy", policyVersion).param("now", database(now))
				.param("id", id).update();
		jdbc.sql("""
				insert into appointment_status_history (
				    id, appointment_id, from_status, to_status, changed_by, reason, idempotency_key, changed_at
				) values (:eventId, :id, :fromStatus, 'SESSION_ENDED', null,
				          'SCHEDULED_WINDOW_ENDED', :key, :now)
				on conflict (appointment_id, idempotency_key) where idempotency_key is not null do nothing
				""").param("eventId", UUID.randomUUID()).param("id", id)
				.param("fromStatus", fromStatus).param("key", "session-ended:" + id)
				.param("now", database(now)).update();
		if (ended == 1) outbox.record(id, UUID.randomUUID(), now);
	}

	void settleChatSession(UUID id, boolean completed, String outcome, String reason, Instant now) {
		var completionFact = completed ? UUID.randomUUID() : null;
		var settled = jdbc.sql("""
				update appointment set status=:status, session_outcome=:outcome,
				       session_outcome_reason=:reason, session_settled_at=:now,
				       completion_fact_id=:completionFact, updated_at=:now, version=version+1
				where id=:id and status='SESSION_ENDED' and session_outcome is null
				""").param("status", completed ? "COMPLETED" : "SESSION_ENDED")
				.param("outcome", outcome).param("reason", reason)
				.param("completionFact", completionFact).param("now", database(now))
				.param("id", id).update();
		if (completed) {
			jdbc.sql("""
					insert into appointment_status_history (
					    id, appointment_id, from_status, to_status, changed_by, reason, idempotency_key, changed_at
					) values (:eventId, :id, 'SESSION_ENDED', 'COMPLETED', null,
					          'EVIDENCE_REQUIREMENTS_MET', :key, :now)
					on conflict (appointment_id, idempotency_key) where idempotency_key is not null do nothing
					""").param("eventId", UUID.randomUUID()).param("id", id)
					.param("key", "session-completed:" + id).param("now", database(now)).update();
			if (settled == 1) outbox.record(id, UUID.randomUUID(), now);
		}
	}

	public void recorded(UUID appointmentId, String fromStatus, String toStatus, UUID actor, String reason,
			String idempotencyKey, String creditOutcome, Instant now) {
		jdbc.sql("""
				insert into appointment_status_history (
				 id, appointment_id, from_status, to_status, changed_by, reason,
				 idempotency_key, changed_at, credit_outcome
				) values (:id, :appointmentId, :fromStatus, :toStatus, :actor, :reason, :key, :now, :creditOutcome)
				""").param("id", UUID.randomUUID()).param("appointmentId", appointmentId)
				.param("fromStatus", fromStatus).param("toStatus", toStatus).param("actor", actor)
				.param("reason", reason).param("key", idempotencyKey).param("now", database(now))
				.param("creditOutcome", creditOutcome).update();
		outbox.record(appointmentId, UUID.randomUUID(), now);
	}

	private OffsetDateTime database(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}
}
