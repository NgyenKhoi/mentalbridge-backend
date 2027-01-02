package com.mentalbridge.consultation.billing;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SubscriptionCancellationRepository {

	private final JdbcClient jdbc;

	SubscriptionCancellationRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	void lock(String key) {
		jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))").param("key", key)
				.query((row, ignored) -> {
					row.getObject(1);
					return Boolean.TRUE;
				}).single();
	}

	int cancelActive(UUID subscriptionId, String status, UUID liveAppointmentId, OffsetDateTime now) {
		return jdbc.sql("""
				update user_subscription set status=:status, ended_at=:now, cancellation_requested_at=:now,
				 cancellation_effective_at=:now, cancellation_live_appointment_id=:liveAppointmentId,
				 updated_at=:now, version=version+1 where id=:subscriptionId and status='ACTIVE'
				""").param("status", status).param("now", now)
				.param("liveAppointmentId", liveAppointmentId)
				.param("subscriptionId", subscriptionId).update();
	}

	void recordCancellation(UUID subscriptionId, String status, String reason, OffsetDateTime now, UUID actorId) {
		jdbc.sql("""
				insert into subscription_status_history
				 (id, subscription_id, from_status, to_status, reason_code, changed_at, changed_by, outcome_code)
				values (:id, :subscriptionId, 'ACTIVE', :status, :reason, :now, :actorId, 'ACCEPTED')
				""").param("id", UUID.randomUUID()).param("subscriptionId", subscriptionId)
				.param("status", status).param("reason", reason).param("now", now)
				.param("actorId", actorId).update();
	}

	void insertCommand(UUID actorId, UUID subscriptionId, String idempotencyKey, String fingerprint, String status,
			OffsetDateTime now, UUID liveAppointmentId, int cancelledAppointments, int revokedCredits) {
		jdbc.sql("""
				insert into subscription_cancellation_command
				 (id, actor_account_id, subscription_id, idempotency_key, request_fingerprint, from_status,
				  accepted_status, requested_at, effective_at, live_appointment_id,
				  cancelled_appointment_count, revoked_credit_count, outcome_code)
				values (:id, :actorId, :subscriptionId, :key, :fingerprint, 'ACTIVE', :status, :now, :now,
				 :liveAppointmentId, :cancelledAppointments, :revokedCredits, 'ACCEPTED')
				""").param("id", UUID.randomUUID()).param("actorId", actorId)
				.param("subscriptionId", subscriptionId).param("key", idempotencyKey)
				.param("fingerprint", fingerprint).param("status", status).param("now", now)
				.param("liveAppointmentId", liveAppointmentId)
				.param("cancelledAppointments", cancelledAppointments).param("revokedCredits", revokedCredits).update();
	}

	Optional<OwnSubscriptionResponse> latestOwn(UUID actorId, OffsetDateTime now, Instant asOf) {
		return jdbc.sql("""
				select s.id, v.plan_code,
				 case when s.status='ACTIVE' and s.current_period_end<=:now then 'ENDED' else s.status end as status,
				 s.current_period_start, s.current_period_end,
				 s.cancellation_requested_at, s.cancellation_effective_at, s.cancellation_live_appointment_id,
				 a.scheduled_end_at from user_subscription s join subscription_plan_version v on v.id=s.plan_version_id
				 left join appointment a on a.id=s.cancellation_live_appointment_id
				 where s.user_id=:actorId order by s.created_at desc, s.id desc limit 1
				""").param("actorId", actorId).param("now", now).query((row, ignored) -> new OwnSubscriptionResponse(
				row.getObject("id", UUID.class), row.getString("plan_code"), row.getString("status"),
				instant(row, "current_period_start"), instant(row, "current_period_end"),
				instant(row, "cancellation_requested_at"), instant(row, "cancellation_effective_at"),
				row.getObject("cancellation_live_appointment_id", UUID.class), instant(row, "scheduled_end_at"),
				asOf)).optional();
	}

	List<UUID> ownersWithPendingCancellation() {
		return jdbc.sql("select user_id from user_subscription where status='CANCEL_PENDING_SESSION_END' limit 100")
				.query(UUID.class).list();
	}

	List<UUID> lockFinalizablePending(UUID ownerId, OffsetDateTime now) {
		return jdbc.sql("""
				select s.id, s.cancellation_live_appointment_id from user_subscription s
				 left join appointment a on a.id=s.cancellation_live_appointment_id
				 where s.user_id=:ownerId and s.status='CANCEL_PENDING_SESSION_END'
				 and (a.id is null or a.status not in ('CONFIRMED','IN_PROGRESS') or a.scheduled_end_at<=:now)
				 for update of s
				""").param("ownerId", ownerId).param("now", now)
				.query((row, ignored) -> row.getObject("id", UUID.class)).list();
	}

	int completePending(UUID subscriptionId, OffsetDateTime now) {
		return jdbc.sql("""
				update user_subscription set status='CANCELLED', cancellation_live_appointment_id=null,
				 updated_at=:now, version=version+1 where id=:id and status='CANCEL_PENDING_SESSION_END'
				""").param("now", now).param("id", subscriptionId).update();
	}

	void recordPendingCompleted(UUID subscriptionId, OffsetDateTime now, UUID actorId) {
		jdbc.sql("""
				insert into subscription_status_history
				 (id, subscription_id, from_status, to_status, reason_code, changed_at, changed_by, outcome_code)
				values (:historyId, :id, 'CANCEL_PENDING_SESSION_END', 'CANCELLED',
				 'LIVE_SESSION_ENDED', :now, :actorId, 'COMPLETED')
				""").param("historyId", UUID.randomUUID()).param("id", subscriptionId)
				.param("now", now).param("actorId", actorId).update();
	}

	List<Appointment> lockFutureAppointments(UUID actorId, OffsetDateTime now) {
		return jdbc.sql("""
				select id, service_credit_id, status from appointment where user_account_id=:actorId
				 and (status='REQUESTED' or (status='CONFIRMED' and scheduled_start_at>:now))
				 order by scheduled_start_at, id for update
				""").param("actorId", actorId).param("now", now)
				.query((row, ignored) -> new Appointment(row.getObject("id", UUID.class),
						row.getObject("service_credit_id", UUID.class), row.getString("status"), null)).list();
	}

	List<UUID> lockUnusedCredits(UUID actorId, UUID subscriptionId) {
		return jdbc.sql("""
				select c.id from service_credit c join service_credit_period p on p.id=c.period_id
				 where p.account_id=:actorId and p.source_reference=:source and c.state in ('AVAILABLE','UPGRADE_HELD')
				 for update of c
				""").param("actorId", actorId).param("source", subscriptionId.toString()).query(UUID.class).list();
	}

	void failPendingUpgrade(UUID subscriptionId, OffsetDateTime now) {
		jdbc.sql("""
				update payment_transaction set status='FAILED', terminal_reason='CANCELLED', failed_at=:now,
				 reconciliation_failures=0,
				 reconciliation_failure_code=case when payment_provider='PAYOS' then 'PAYOS_CANCEL_PENDING' end,
				 reconciliation_next_at=case when payment_provider='PAYOS' then :now end,
				 updated_at=:now, version=version+1 where subscription_id=:subscriptionId
				 and purpose='UPGRADE' and status='PENDING'
				""").param("now", now).param("subscriptionId", subscriptionId).update();
		jdbc.sql("""
				update subscription_upgrade set status='FAILED', updated_at=:now, version=version+1
				 where subscription_id=:subscriptionId and status='PENDING_PAYMENT'
				""").param("now", now).param("subscriptionId", subscriptionId).update();
	}

	void deletePaidEntitlement(UUID actorId, UUID subscriptionId) {
		jdbc.sql("""
				delete from current_service_entitlement
				 where account_id=:actorId and source='PAID' and source_reference=:source
				""").param("actorId", actorId)
				.param("source", subscriptionId.toString()).update();
	}

	List<Appointment> lockLiveAppointments(UUID actorId, OffsetDateTime now) {
		return jdbc.sql("""
				select id, service_credit_id, status, scheduled_end_at from appointment
				 where user_account_id=:actorId and scheduled_start_at<=:now and scheduled_end_at>:now
				 and status in ('CONFIRMED','IN_PROGRESS') order by scheduled_start_at, id for update
				""").param("actorId", actorId).param("now", now)
				.query((row, ignored) -> new Appointment(row.getObject("id", UUID.class),
						row.getObject("service_credit_id", UUID.class), row.getString("status"),
						row.getTimestamp("scheduled_end_at").toInstant())).list();
	}

	Subscription subscription(UUID subscriptionId, boolean lock) {
		return jdbc.sql("""
				select s.id, s.user_id, v.plan_code, s.status, s.current_period_start, s.current_period_end,
				 s.cancellation_requested_at, s.cancellation_effective_at, s.cancellation_live_appointment_id,
				 a.scheduled_end_at from user_subscription s join subscription_plan_version v on v.id=s.plan_version_id
				 left join appointment a on a.id=s.cancellation_live_appointment_id where s.id=:id
				""" + (lock ? " for update of s" : "")).param("id", subscriptionId)
				.query((row, ignored) -> new Subscription(row.getObject("id", UUID.class),
						row.getObject("user_id", UUID.class), row.getString("plan_code"), row.getString("status"),
						instant(row, "current_period_start"), instant(row, "current_period_end"),
						instant(row, "cancellation_requested_at"), instant(row, "cancellation_effective_at"),
						row.getObject("cancellation_live_appointment_id", UUID.class), instant(row, "scheduled_end_at")))
				.optional().orElse(null);
	}

	Command command(UUID actorId, String key) {
		return jdbc.sql("""
				select subscription_id, request_fingerprint, cancelled_appointment_count, revoked_credit_count
				 from subscription_cancellation_command where actor_account_id=:actorId and idempotency_key=:key
				""").param("actorId", actorId).param("key", key).query((row, ignored) -> new Command(
				row.getObject("subscription_id", UUID.class), row.getString("request_fingerprint"),
				row.getInt("cancelled_appointment_count"), row.getInt("revoked_credit_count"))).optional().orElse(null);
	}

	private static Instant instant(java.sql.ResultSet row, String column) throws java.sql.SQLException {
		var value = row.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}

	record Appointment(UUID id, UUID creditId, String status, Instant scheduledEndAt) { }
	record Command(UUID subscriptionId, String fingerprint, int cancelledAppointments, int revokedCredits) { }
	record Subscription(UUID id, UUID userId, String planCode, String status, Instant periodStart,
			Instant periodEnd, Instant cancellationRequestedAt, Instant cancellationEffectiveAt,
			UUID liveAppointmentId, Instant liveSessionEndsAt) { }
}
