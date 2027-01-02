package com.mentalbridge.consultation.appointment;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class AppointmentStatusOutbox {

	private final JdbcClient jdbc;

	public AppointmentStatusOutbox(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public void record(UUID appointmentId, UUID correlationId, Instant occurredAt) {
		jdbc.sql("""
				insert into appointment_outbox_event (
				 id, appointment_id, appointment_version, correlation_id, payload,
				 occurred_at, created_at
				)
				select :id, appointment.id, appointment.version, :correlationId,
				 jsonb_build_object(
				   'appointmentId', appointment.id::text,
				   'ownerAccountId', appointment.user_account_id::text,
				   'specialistAccountId', appointment.specialist_account_id::text,
				   'cancellationActorRole', case when appointment.status='CANCELLED' and appointment.cancelled_by=appointment.specialist_account_id then 'SPECIALIST' else null end,
				   'status', appointment.status,
				   'scheduledStartAt', to_char(appointment.scheduled_start_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
				   'modality', appointment.modality,
				   'replacesAppointmentId', appointment.replaces_appointment_id::text
				 ), :occurredAt, :occurredAt
				from appointment where appointment.id=:appointmentId
				  and appointment.modality in ('IN_APP_CHAT', 'IN_APP_VIDEO')
				on conflict (appointment_id, appointment_version) do nothing
				""").param("id", UUID.randomUUID()).param("appointmentId", appointmentId)
				.param("correlationId", correlationId).param("occurredAt", database(occurredAt)).update();
	}

	Optional<AppointmentOutboxRelay.PendingEvent> lockNextDue(Instant now) {
		return jdbc.sql("""
				select id, appointment_id, appointment_version, correlation_id,
				       payload::text, occurred_at, attempt_count
				from appointment_outbox_event
				where published_at is null and coalesce(next_attempt_at, occurred_at)<=:now
				order by coalesce(next_attempt_at, occurred_at), occurred_at, id
				for update skip locked limit 1
				""").param("now", database(now))
				.query((row, ignored) -> new AppointmentOutboxRelay.PendingEvent(row.getObject("id", UUID.class),
						row.getObject("appointment_id", UUID.class), row.getLong("appointment_version"),
						row.getObject("correlation_id", UUID.class), row.getString("payload"),
						row.getTimestamp("occurred_at").toInstant(), row.getInt("attempt_count") + 1)).optional();
	}

	void lease(UUID id, int attempt, Instant lease) {
		jdbc.sql("update appointment_outbox_event set attempt_count=:attempt, next_attempt_at=:lease where id=:id")
				.param("attempt", attempt).param("lease", database(lease))
				.param("id", id).update();
	}

	void markPublished(UUID id, Instant now) {
		jdbc.sql("update appointment_outbox_event set published_at=:now, next_attempt_at=null where id=:id and published_at is null")
				.param("now", database(now)).param("id", id).update();
	}

	void scheduleRetry(UUID id, Instant next) {
		jdbc.sql("update appointment_outbox_event set next_attempt_at=:next where id=:id and published_at is null")
				.param("next", database(next)).param("id", id).update();
	}

	private OffsetDateTime database(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}
}
