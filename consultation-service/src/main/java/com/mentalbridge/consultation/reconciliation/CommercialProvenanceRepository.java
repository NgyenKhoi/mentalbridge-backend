package com.mentalbridge.consultation.reconciliation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.mentalbridge.consultation.billing.AdminBillingQueries;
import com.mentalbridge.consultation.billing.AdminPaymentResponse;
import com.mentalbridge.consultation.earnings.AdminPayoutQueries;
import com.mentalbridge.consultation.earnings.AdminPayoutResponse;

/** Read-only provenance lookups; each list query takes its row limit (the caller passes one above its cap). */
@Repository
class CommercialProvenanceRepository {

	private final JdbcClient jdbc;

	CommercialProvenanceRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	UUID paymentSubscription(UUID paymentId) {
		return jdbc.sql("select subscription_id from payment_transaction where id=:id")
				.param("id", paymentId).query(UUID.class).optional().orElse(null);
	}

	List<UUID> payoutEarnings(UUID payoutId, int limit) {
		return jdbc.sql("select earning_id from specialist_payout_item where payout_id = :payoutId order by earning_id limit " + limit)
				.param("payoutId", payoutId).query(UUID.class).list();
	}

	List<EarningLink> earningLinks(Collection<UUID> earningIds) {
		var inClause = inClause(earningIds);
		return jdbc.sql("select appointment_id, consumed_credit_id from specialist_earning where id in (" + inClause + ")")
				.query((row, ignored) -> new EarningLink(row.getObject("appointment_id", UUID.class),
						row.getObject("consumed_credit_id", UUID.class)))
				.list();
	}

	List<UUID> earningPayouts(UUID earningId) {
		return jdbc.sql("select payout_id from specialist_payout_item where earning_id = :earningId")
				.param("earningId", earningId).query(UUID.class).list();
	}

	EarningLink earningLink(UUID earningId) {
		return jdbc.sql("select appointment_id, consumed_credit_id from specialist_earning where id = :earningId")
				.param("earningId", earningId)
				.query((r, ignored) -> new EarningLink(r.getObject("appointment_id", UUID.class),
						r.getObject("consumed_credit_id", UUID.class)))
				.optional().orElse(null);
	}

	UUID appointmentCredit(UUID appointmentId) {
		return jdbc.sql("select service_credit_id from appointment where id = :appointmentId")
				.param("appointmentId", appointmentId).query(UUID.class).optional().orElse(null);
	}

	List<UUID> appointmentEarnings(UUID appointmentId) {
		return jdbc.sql("select id from specialist_earning where appointment_id = :appointmentId")
				.param("appointmentId", appointmentId).query(UUID.class).list();
	}

	List<UUID> payoutsOfEarnings(Collection<UUID> earningIds) {
		var inClause = inClause(earningIds);
		return jdbc.sql("select payout_id from specialist_payout_item where earning_id in (" + inClause + ")")
				.query(UUID.class).list();
	}

	List<UUID> directPaymentCredits(UUID paymentId, int limit) {
		return jdbc.sql("""
				select c.id
				from payment_transaction pt
				join user_subscription s on s.id = pt.subscription_id
				join service_credit_period p on p.source = 'PAID'
				  and p.source_reference = pt.subscription_id::text
				  and p.account_id = s.user_id
				  and p.plan_version = pt.target_plan_version_id::text
				  and p.period_start = pt.paid_at
				join service_credit c on c.period_id = p.id
				where pt.id = :paymentId and pt.status = 'SUCCEEDED'
				  and not exists (
				    select 1 from payment_transaction other
				    where other.id <> pt.id and other.subscription_id = pt.subscription_id
				      and other.target_plan_version_id = pt.target_plan_version_id
				      and other.status = 'SUCCEEDED' and other.paid_at = pt.paid_at
				  )
				order by c.created_at, c.id
				limit %d
				""".formatted(limit))
				.param("paymentId", paymentId).query(UUID.class).list();
	}

	List<UUID> paidSubscriptionCredits(Collection<UUID> subscriptionIds, int limit) {
		var inClause = inClause(subscriptionIds);
		return jdbc.sql("""
				select c.id
				from service_credit c
				join service_credit_period p on p.id=c.period_id
				where p.source = 'PAID' and p.source_reference in (""" + inClause + """
				) order by c.created_at, c.id limit """ + " " + limit)
				.query(UUID.class).list();
	}

	List<AdminCommercialProvenanceResponse.AdminSubscriptionSummary> subscriptions(Collection<UUID> subscriptionIds,
			Instant now, int limit) {
		var inClause = inClause(subscriptionIds);
		return jdbc.sql("""
				select s.id, s.user_id, s.plan_version_id, v.plan_code, v.pricing_policy_version,
				 %s as status,
				 s.current_period_start, s.current_period_end, s.created_at
				from user_subscription s
				join subscription_plan_version v on v.id=s.plan_version_id
				where s.id in (""".formatted(AdminBillingQueries.EFFECTIVE_SUBSCRIPTION_STATUS) + inClause + ") order by s.created_at desc, s.id desc limit " + limit)
				.param("now", Timestamp.from(now))
				.query((row, ignored) -> new AdminCommercialProvenanceResponse.AdminSubscriptionSummary(
						row.getObject("id", UUID.class),
						row.getObject("user_id", UUID.class),
						row.getObject("plan_version_id", UUID.class),
						row.getString("plan_code"),
						row.getString("pricing_policy_version"),
						row.getString("status"),
						instant(row, "current_period_start"),
						instant(row, "current_period_end"),
						row.getTimestamp("created_at").toInstant()))
				.list();
	}

	/** Lists the payments, the queried payment first when one was named. */
	List<AdminPaymentResponse.Item> payments(Collection<UUID> paymentIds, UUID queriedPaymentId, int limit) {
		var sql = new StringBuilder("""
				select pt.id, pt.subscription_id, pt.target_plan_version_id, v.plan_code, v.pricing_policy_version,
				 pt.purpose, pt.payment_provider, pt.status, pt.amount_minor, pt.currency,
				 pt.created_at, pt.paid_at, pt.failed_at
				from payment_transaction pt join subscription_plan_version v on v.id=pt.target_plan_version_id
				where 1=0
				""");
		if (!paymentIds.isEmpty()) {
			var inClause = inClause(paymentIds);
			sql.append(" or pt.id in (").append(inClause).append(")");
		}
		if (queriedPaymentId != null) {
			sql.append(" order by case when pt.id = '").append(queriedPaymentId).append("' then 0 else 1 end,");
		} else {
			sql.append(" order by");
		}
		sql.append(" pt.created_at desc, pt.id desc limit ").append(limit);

		return jdbc.sql(sql.toString())
				.query((row, ignored) -> AdminBillingQueries.paymentItem(row))
				.list();
	}

	List<AdminCommercialProvenanceResponse.AdminCreditSummary> credits(Collection<UUID> creditIds, int limit) {
		var inClause = inClause(creditIds);
		return jdbc.sql("""
				select c.id, c.period_id, c.ordinal, c.state, p.credit_allocation_minor, c.appointment_id, c.created_at
				from service_credit c
				join service_credit_period p on p.id=c.period_id
				where c.id in (""" + inClause + ") order by p.period_start desc, c.ordinal asc, c.id asc limit " + limit)
				.query((row, ignored) -> new AdminCommercialProvenanceResponse.AdminCreditSummary(
						row.getObject("id", UUID.class),
						row.getObject("period_id", UUID.class),
						row.getInt("ordinal"),
						row.getString("state"),
						row.getLong("credit_allocation_minor"),
						row.getObject("appointment_id", UUID.class),
						row.getTimestamp("created_at").toInstant()))
				.list();
	}

	List<AdminCommercialProvenanceResponse.AdminAppointmentSummary> appointments(Collection<UUID> appointmentIds,
			int limit) {
		var inClause = inClause(appointmentIds);
		return jdbc.sql("""
				select id, specialist_account_id, service_credit_id, status, modality, session_outcome,
				 completion_fact_id, scheduled_start_at, scheduled_end_at, session_settled_at
				from appointment where id in (""" + inClause + ") order by scheduled_start_at desc, id desc limit " + limit)
				.query((row, ignored) -> new AdminCommercialProvenanceResponse.AdminAppointmentSummary(
						row.getObject("id", UUID.class),
						row.getObject("specialist_account_id", UUID.class),
						row.getObject("service_credit_id", UUID.class),
						row.getString("status"),
						row.getString("modality"),
						row.getString("session_outcome"),
						row.getObject("completion_fact_id", UUID.class),
						row.getTimestamp("scheduled_start_at").toInstant(),
						row.getTimestamp("scheduled_end_at").toInstant(),
						instant(row, "session_settled_at")))
				.list();
	}

	List<AdminCommercialProvenanceResponse.AdminDisputeSummary> disputes(Collection<UUID> appointmentIds, int limit) {
		var inClause = inClause(appointmentIds);
		return jdbc.sql("""
				select id, appointment_id, opened_by_role, reason_code, status, resolution_outcome,
				 resolution_reason, opened_at, resolved_at
				from appointment_dispute where appointment_id in (""" + inClause + ") order by opened_at desc, id desc limit " + limit)
				.query((row, ignored) -> new AdminCommercialProvenanceResponse.AdminDisputeSummary(
						row.getObject("id", UUID.class),
						row.getObject("appointment_id", UUID.class),
						row.getString("opened_by_role"),
						row.getString("reason_code"),
						row.getString("status"),
						row.getString("resolution_outcome"),
						row.getString("resolution_reason"),
						row.getTimestamp("opened_at").toInstant(),
						instant(row, "resolved_at")))
				.list();
	}

	List<AdminCommercialProvenanceResponse.AdminEarningSummary> earnings(Collection<UUID> earningIds, int limit) {
		var inClause = inClause(earningIds);
		return jdbc.sql("""
				select id, appointment_id, consumed_credit_id, specialist_account_id, plan_version,
				 credit_allocation_minor, specialist_share_bps, specialist_amount_minor,
				 platform_allocation_minor, status, earned_at, settlement_available_at, paid_at
				from specialist_earning where id in (""" + inClause + ") order by earned_at desc, id desc limit " + limit)
				.query((row, ignored) -> new AdminCommercialProvenanceResponse.AdminEarningSummary(
						row.getObject("id", UUID.class),
						row.getObject("appointment_id", UUID.class),
						row.getObject("consumed_credit_id", UUID.class),
						row.getObject("specialist_account_id", UUID.class),
						row.getString("plan_version"),
						row.getLong("credit_allocation_minor"),
						row.getInt("specialist_share_bps"),
						row.getLong("specialist_amount_minor"),
						row.getLong("platform_allocation_minor"),
						row.getString("status"),
						row.getTimestamp("earned_at").toInstant(),
						row.getTimestamp("settlement_available_at").toInstant(),
						instant(row, "paid_at")))
				.list();
	}

	List<AdminPayoutResponse.Item> payouts(Collection<UUID> payoutIds, int limit) {
		var inClause = inClause(payoutIds);
		return jdbc.sql("""
				select p.id, p.specialist_account_id, d.display_hint, p.amount_minor, p.currency,
				 p.payout_provider, p.status, count(i.earning_id)::integer earning_count,
				 max(a.provider_payout_reference) provider_reference, p.last_failure_code,
				 p.requested_at, p.completed_at, p.closed_at, max(a.reconciliation_status) reconciliation_status,
			 max(a.next_reconciliation_at) next_reconciliation_at, max(a.review_required_at) review_required_at
				from specialist_payout p
				join specialist_payout_destination d on d.id=p.destination_id
				join specialist_payout_item i on i.payout_id=p.id
				left join specialist_payout_attempt a on a.payout_id=p.id
				 and a.attempt_number=(select max(latest.attempt_number) from specialist_payout_attempt latest where latest.payout_id=p.id)
				where p.id in (""" + inClause + """
				)
				group by p.id, d.display_hint
				order by p.requested_at desc, p.id desc limit
				""" + limit)
				.query((row, ignored) -> AdminPayoutQueries.payoutItem(row))
				.list();
	}

	List<CreditSource> creditSources(Collection<UUID> creditIds, int limit) {
		var inClause = inClause(creditIds);
		return jdbc.sql("""
				select c.id, p.source, p.source_reference
				from service_credit c join service_credit_period p on p.id=c.period_id
				where c.id in (""" + inClause + ") order by c.id limit " + limit)
				.query((row, ignored) -> new CreditSource(
						row.getObject("id", UUID.class),
						row.getString("source"),
						row.getString("source_reference")))
				.list();
	}

	List<UUID> upgradeSubscriptions(Collection<UUID> creditIds, int limit) {
		var inClause = inClause(creditIds);
		return jdbc.sql("""
				select distinct u.subscription_id from subscription_upgrade_credit uc
				join subscription_upgrade u on u.id=uc.upgrade_id
				where uc.credit_id in (""" + inClause + ") order by u.subscription_id limit " + limit)
				.query(UUID.class).list();
	}

	List<UUID> subscriptionPayments(Collection<UUID> subscriptionIds, int limit) {
		var inClause = inClause(subscriptionIds);
		return jdbc.sql("select id from payment_transaction where subscription_id in (" + inClause + ") order by created_at desc, id desc limit " + limit)
				.query(UUID.class).list();
	}

	List<UUID> creditAppointments(Collection<UUID> creditIds, int limit) {
		var inClause = inClause(creditIds);
		var sql = """
				select a.id from appointment a
				where a.service_credit_id in (%s)
				order by
				  case
				    when a.id in (select c.appointment_id from service_credit c where c.id in (%s) and c.appointment_id is not null) then 0
				    when a.status = 'COMPLETED' then 1
				    else 2
				  end,
				  a.scheduled_start_at desc,
				  a.id desc
				limit %d
				""".formatted(inClause, inClause, limit);
		return jdbc.sql(sql).query(UUID.class).list();
	}

	List<UUID> appointmentEarnings(Collection<UUID> appointmentIds, int limit) {
		return jdbc.sql("select id from specialist_earning where appointment_id in (" + inClause(appointmentIds)
				+ ") order by earned_at, id limit " + limit)
				.query(UUID.class).list();
	}

	List<UUID> earningPayouts(Collection<UUID> earningIds, int limit) {
		return jdbc.sql("select distinct payout_id from specialist_payout_item where earning_id in (" + inClause(earningIds)
				+ ") order by payout_id limit " + limit)
				.query(UUID.class).list();
	}

	// UUID values only, so quoting them inline cannot inject SQL.
	private static String inClause(Collection<UUID> ids) {
		return String.join(",", ids.stream().map(id -> "'" + id + "'").toList());
	}

	private static Instant instant(ResultSet row, String column) throws SQLException {
		var value = row.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}

	record EarningLink(UUID appointmentId, UUID creditId) { }

	record CreditSource(UUID creditId, String source, String sourceReference) { }
}
