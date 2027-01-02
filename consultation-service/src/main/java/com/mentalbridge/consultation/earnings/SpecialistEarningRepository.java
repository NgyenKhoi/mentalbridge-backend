package com.mentalbridge.consultation.earnings;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SpecialistEarningRepository {

	private final JdbcClient jdbc;

	SpecialistEarningRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<String> approvalStatus(UUID specialistId) {
		return jdbc.sql("select approval_status from specialist_profile where account_id=:id")
				.param("id", specialistId).query(String.class).optional();
	}

	Optional<Source> lockCompletedSource(UUID appointmentId) {
		return jdbc.sql("""
				select a.id, a.completion_fact_id, a.service_credit_id, a.specialist_account_id,
				       a.session_settled_at, p.plan_version, p.credit_allocation_minor
				from appointment a
				join service_credit c on c.id=a.service_credit_id
				join service_credit_period p on p.id=c.period_id
				where a.id=:appointmentId and a.status='COMPLETED' and a.session_outcome='COMPLETED'
				  and a.completion_fact_id is not null and c.state='CONSUMED'
				  and c.appointment_id=a.id
				for update of a, c
				""").param("appointmentId", appointmentId).query((row, ignored) -> new Source(
				row.getObject("id", UUID.class), row.getObject("completion_fact_id", UUID.class),
				row.getObject("service_credit_id", UUID.class), row.getObject("specialist_account_id", UUID.class),
				row.getTimestamp("session_settled_at").toInstant(), row.getString("plan_version"),
				row.getLong("credit_allocation_minor"))).optional();
	}

	void insertPendingSettlement(Source value, String currency, long allocation, int share, long specialistAmount,
			long platformAmount, String source, String policy, OffsetDateTime earnedAt, OffsetDateTime availableAt,
			OffsetDateTime now) {
		jdbc.sql("""
				insert into specialist_earning (
				 id, appointment_id, completion_fact_id, consumed_credit_id, specialist_account_id,
				 plan_version, currency, credit_allocation_minor, specialist_share_bps,
				 specialist_amount_minor, platform_allocation_minor, idempotency_source,
				 status, earned_at, settlement_available_at, created_at, updated_at,
				 earning_policy_version
				) values (
				 :id, :appointmentId, :completionFactId, :creditId, :specialistId,
				 :planVersion, :currency, :allocation, :share,
				 :specialistAmount, :platformAmount, :source,
				 'PENDING_SETTLEMENT', :earnedAt, :availableAt, :now, :now, :policy
				) on conflict (appointment_id) do nothing
				""").param("id", UUID.randomUUID()).param("appointmentId", value.appointmentId())
				.param("completionFactId", value.completionFactId()).param("creditId", value.creditId())
				.param("specialistId", value.specialistId()).param("planVersion", value.planVersion())
				.param("currency", currency).param("allocation", allocation)
				.param("share", share).param("specialistAmount", specialistAmount)
				.param("platformAmount", platformAmount)
				.param("source", source)
				.param("policy", policy)
				.param("earnedAt", earnedAt).param("availableAt", availableAt)
				.param("now", now).update();
	}

	SpecialistEarningsResponse.Balance balance(UUID specialistId) {
		return jdbc.sql("""
				with allocations as (
				 select i.earning_id, sum(i.amount_minor) reserved,
				  sum(i.amount_minor) filter (where p.status='FAILED') retry_pending,
				  sum(i.amount_minor) filter (where p.status in ('PENDING','PROCESSING','UNKNOWN')) processing,
				  sum(i.amount_minor) filter (where p.status='SUCCEEDED') paid
				 from specialist_payout_item i join specialist_payout p on p.id=i.payout_id
				 where i.released_at is null and p.specialist_account_id=:specialistId group by i.earning_id
				)
				select
				 coalesce(sum(e.specialist_amount_minor-coalesce(a.reserved,0)) filter (where e.status='PENDING_SETTLEMENT'),0) pending,
				 coalesce(sum(e.specialist_amount_minor-coalesce(a.reserved,0)) filter (where e.status='AVAILABLE'),0) available,
				 coalesce(sum(a.retry_pending),0) retry_pending,
				 coalesce(sum(a.processing),0) processing,
				 coalesce(sum(a.paid),0) paid
				from specialist_earning e left join allocations a on a.earning_id=e.id where e.specialist_account_id=:specialistId
				""").param("specialistId", specialistId).query((row, ignored) -> new SpecialistEarningsResponse.Balance(
				row.getLong("pending"), row.getLong("available"), row.getLong("processing"), row.getLong("paid"), row.getLong("retry_pending"))).single();
	}

	List<SpecialistEarningsResponse.Earning> recentEarnings(UUID specialistId) {
		return jdbc.sql("""
				select id, appointment_id, consumed_credit_id, plan_version, credit_allocation_minor,
				 specialist_share_bps, specialist_amount_minor, status, earned_at, settlement_available_at
				from specialist_earning where specialist_account_id=:specialistId
				order by earned_at desc, id desc limit 100
				""").param("specialistId", specialistId).query((row, ignored) -> new SpecialistEarningsResponse.Earning(
				row.getObject("id", UUID.class), row.getObject("appointment_id", UUID.class),
				row.getObject("consumed_credit_id", UUID.class), row.getString("plan_version"),
				row.getLong("credit_allocation_minor"), row.getInt("specialist_share_bps") / 100,
				row.getLong("specialist_amount_minor"), row.getString("status"),
				row.getTimestamp("earned_at").toInstant(), row.getTimestamp("settlement_available_at").toInstant())).list();
	}

	List<SpecialistEarningsResponse.Payout> recentPayouts(UUID specialistId) {
		return jdbc.sql("""
				select p.id, p.destination_id, p.amount_minor, p.payout_provider, p.status,
				 a.provider_payout_reference, p.last_failure_code, p.requested_at, p.completed_at, p.closed_at,
				 a.reconciliation_status, a.next_reconciliation_at, a.review_required_at
				from specialist_payout p
				left join specialist_payout_attempt a on a.payout_id=p.id
				 and a.attempt_number=(select max(latest.attempt_number) from specialist_payout_attempt latest where latest.payout_id=p.id)
				where p.specialist_account_id=:specialistId
				order by p.requested_at desc, p.id desc limit 100
				""").param("specialistId", specialistId).query((row, ignored) -> new SpecialistEarningsResponse.Payout(
				row.getObject("id", UUID.class), row.getObject("destination_id", UUID.class), row.getLong("amount_minor"),
				row.getString("payout_provider"), row.getString("status"), row.getString("provider_payout_reference"),
				row.getString("last_failure_code"), row.getTimestamp("requested_at").toInstant(),
				instant(row, "completed_at"), row.getString("reconciliation_status"),
				instant(row, "next_reconciliation_at"), instant(row, "review_required_at"), instant(row, "closed_at"))).list();
	}

	private Instant instant(ResultSet row, String column) throws SQLException {
		var value = row.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}

	record Source(UUID appointmentId, UUID completionFactId, UUID creditId, UUID specialistId,
			Instant earnedAt, String planVersion, long creditAllocationVnd) {
	}
}
