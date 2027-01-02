package com.mentalbridge.consultation.specialist;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

// Public only so the shared relay transaction test can register it as a bean.
@Repository
public class ConsultationAdminAuditOutboxRepository {

	private final JdbcClient jdbc;

	ConsultationAdminAuditOutboxRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	void insertIfAbsent(String deduplicationKey, ConsultationAdminAuditEvent event, String payloadJson,
			Instant createdAt) {
		jdbc.sql("""
				insert into consultation_admin_audit_outbox (
				    id, deduplication_key, event_type, correlation_id, target_account_id,
				    payload, occurred_at, created_at
				) values (
				    :id, :deduplicationKey, :eventType, :correlationId, :targetAccountId,
				    :payload::jsonb, :occurredAt, :createdAt
				) on conflict (deduplication_key) do nothing
				""").param("id", event.eventId())
				.param("deduplicationKey", deduplicationKey)
				.param("eventType", event.eventType())
				.param("correlationId", event.correlationId())
				.param("targetAccountId", event.targetAccountId())
				.param("payload", payloadJson)
				.param("occurredAt", database(event.occurredAt()))
				.param("createdAt", database(createdAt))
				.update();
	}

	Optional<PendingOutboxEvent> lockNextDue(Instant now) {
		return jdbc.sql("""
				select id, target_account_id, payload::text, occurred_at, attempt_count
				from consultation_admin_audit_outbox
				where published_at is null and coalesce(next_attempt_at, occurred_at) <= :now
				order by coalesce(next_attempt_at, occurred_at), occurred_at, id
				for update skip locked limit 1
				""").param("now", database(now))
				.query((row, ignored) -> new PendingOutboxEvent(
						row.getObject("id", UUID.class),
						row.getObject("target_account_id", UUID.class),
						row.getString("payload"),
						row.getTimestamp("occurred_at").toInstant(),
						row.getInt("attempt_count") + 1
				)).optional();
	}

	void lease(UUID id, int attempt, Instant leaseUntil) {
		jdbc.sql("update consultation_admin_audit_outbox set attempt_count = :attempt, next_attempt_at = :lease where id = :id")
				.param("attempt", attempt)
				.param("lease", database(leaseUntil))
				.param("id", id)
				.update();
	}

	void markPublished(UUID id, Instant now) {
		jdbc.sql("update consultation_admin_audit_outbox set published_at = :now, next_attempt_at = null where id = :id and published_at is null")
				.param("now", database(now))
				.param("id", id)
				.update();
	}

	void scheduleRetry(UUID id, Instant next) {
		jdbc.sql("update consultation_admin_audit_outbox set next_attempt_at = :next where id = :id and published_at is null")
				.param("next", database(next))
				.param("id", id)
				.update();
	}

	private OffsetDateTime database(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	record PendingOutboxEvent(UUID id, UUID targetAccountId, String payload, Instant occurredAt, int attempt) {
	}
}
