package com.mentalbridge.consultation.reconciliation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class CommercialReconciliationQueries {

	// Each total counts the same filtered rows that its list shows, so the two cannot drift apart.
	private static final String WEBHOOK_RECEIPTS = """
				select p1.id, p1.order_id, 'MOMO' as provider, p1.trans_id, p1.processing_status, p1.failure_code, p1.received_at,
				 case when p1.trans_id > 0 and exists (select 1 from momo_payment_ipn p2 where p2.id <> p1.id and p2.trans_id = p1.trans_id and p2.order_id <> p1.order_id) then 'DUPLICATE_TRANS_ID'
				      when p1.failure_code = 'PAYMENT_ALREADY_FINAL' or exists (select 1 from momo_payment_ipn p2 where p2.id <> p1.id and p2.order_id = p1.order_id and p2.request_id = p1.request_id and p2.result_code = p1.result_code) then 'DUPLICATE_DELIVERY'
				      when p1.processing_status = 'RECEIVED' then 'PENDING_PROCESSING'
				      when p1.processing_status = 'VERIFIED_UNMATCHED' then 'VERIFIED_UNMATCHED'
				      when p1.processing_status = 'PROCESSING_FAILED' or p1.failure_code in ('MOMO_PAYMENT_FAILED', 'PAYMENT_EXPIRED') then 'PROCESSING_FAILED'
				      else 'DISCREPANCY' end as discrepancy_type
				from momo_payment_ipn p1
				where (p1.processing_status in ('RECEIVED', 'VERIFIED_UNMATCHED', 'PROCESSING_FAILED'))
				   or (p1.failure_code in ('PAYMENT_ALREADY_FINAL', 'MOMO_PAYMENT_FAILED', 'PAYMENT_EXPIRED'))
				   or (p1.trans_id > 0 and exists (select 1 from momo_payment_ipn p2 where p2.id <> p1.id and p2.trans_id = p1.trans_id and p2.order_id <> p1.order_id))
				   or (exists (select 1 from momo_payment_ipn p2 where p2.id <> p1.id and p2.order_id = p1.order_id and p2.request_id = p1.request_id and p2.result_code = p1.result_code))
				union all
				select p1.id, p1.order_code::text as order_id, 'PAYOS' as provider, null::bigint as trans_id,
				 p1.processing_status, p1.failure_code, p1.received_at,
				 case when p1.failure_code = 'REFERENCE_CONFLICT' then 'DUPLICATE_TRANS_ID'
				      when p1.processing_status = 'RECEIVED' then 'PENDING_PROCESSING'
				      when p1.processing_status = 'VERIFIED_UNMATCHED' then 'VERIFIED_UNMATCHED'
				      when p1.processing_status = 'PROCESSING_FAILED' then 'PROCESSING_FAILED'
				      else 'DISCREPANCY' end as discrepancy_type
				from payos_payment_webhook p1
				where p1.processing_status in ('RECEIVED', 'VERIFIED_UNMATCHED', 'PROCESSING_FAILED')
				union all
				select p.id, p.order_code::text as order_id, 'PAYOS' as provider, null::bigint as trans_id,
				 'PAYMENT_REVIEW' as processing_status, p.reconciliation_failure_code as failure_code,
				 p.failed_at as received_at, 'PAYMENT_REVIEW' as discrepancy_type
				from payment_transaction p
				where p.payment_provider='PAYOS' and p.status='FAILED'
				 and p.reconciliation_failure_code='PAYOS_REVIEW_DEADLINE'
				""";

	private static final String PAYOUT_DISCREPANCIES = """
				select p.id, p.specialist_account_id, d.display_hint, p.amount_minor, p.currency, p.payout_provider,
				 p.status, p.last_failure_code, p.requested_at, a.reconciliation_status,a.review_required_at
				from specialist_payout p
				join specialist_payout_destination d on d.id=p.destination_id
				left join specialist_payout_attempt a on a.payout_id=p.id and a.attempt_number=(select max(x.attempt_number) from specialist_payout_attempt x where x.payout_id=p.id)
				where p.status in ('FAILED', 'UNKNOWN') or p.last_failure_code is not null or a.reconciliation_status='NEEDS_REVIEW'
				""";

	private static final String HELD_EARNINGS = """
				select e.id, e.appointment_id, e.specialist_account_id, e.specialist_amount_minor, e.status,
				 e.earned_at, e.settlement_available_at,
				 case when exists (select 1 from appointment_dispute d where d.appointment_id=e.appointment_id and d.status='OPEN') then 'APPOINTMENT_DISPUTED'
				      when e.settlement_available_at > current_timestamp then 'SETTLEMENT_WINDOW_ACTIVE'
				      else 'HELD_PENDING_PROMOTION' end as hold_reason
				from specialist_earning e
				where e.status = 'PENDING_SETTLEMENT'
				   or exists (select 1 from appointment_dispute d where d.appointment_id=e.appointment_id and d.status='OPEN')
				""";

	private static final String OPEN_DISPUTES = """
				select id, appointment_id, opened_by_role, reason_code, status, resolution_outcome, opened_at, eligible_until
				from appointment_dispute
				where status = 'OPEN' or resolution_outcome = 'RELEASE_USER_CREDIT'
				""";

	private final JdbcClient jdbc;
	private final Clock clock;

	public CommercialReconciliationQueries(JdbcClient jdbc, Clock clock) {
		this.jdbc = jdbc;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public AdminCommercialDiscrepancyResponse discrepancies() {
		var webhooks = jdbc.sql("select * from (\n" + WEBHOOK_RECEIPTS + ") receipts order by received_at desc, id desc limit 50\n")
				.query((row, ignored) -> new AdminCommercialDiscrepancyResponse.WebhookDiscrepancy(
						row.getObject("id", UUID.class),
						row.getString("order_id"),
						row.getString("provider"),
						row.getObject("trans_id", Long.class),
						row.getString("discrepancy_type"),
						row.getString("processing_status"),
						row.getString("failure_code"),
						row.getTimestamp("received_at").toInstant()))
				.list();

		var payouts = jdbc.sql(PAYOUT_DISCREPANCIES + "order by p.requested_at desc, p.id desc limit 50\n")
				.query((row, ignored) -> new AdminCommercialDiscrepancyResponse.PayoutDiscrepancy(
						row.getObject("id", UUID.class),
						row.getObject("specialist_account_id", UUID.class),
						row.getString("display_hint"),
						row.getLong("amount_minor"),
						row.getString("currency"),
						row.getString("payout_provider"),
						row.getString("status"),
						row.getString("last_failure_code"),
						row.getTimestamp("requested_at").toInstant(),row.getString("reconciliation_status"),instant(row,"review_required_at")))
				.list();

		var heldEarnings = jdbc.sql(HELD_EARNINGS + "order by e.earned_at desc, e.id desc limit 50\n")
				.query((row, ignored) -> new AdminCommercialDiscrepancyResponse.HeldEarningDiscrepancy(
						row.getObject("id", UUID.class),
						row.getObject("appointment_id", UUID.class),
						row.getObject("specialist_account_id", UUID.class),
						row.getLong("specialist_amount_minor"),
						row.getString("status"),
						row.getString("hold_reason"),
						row.getTimestamp("earned_at").toInstant(),
						row.getTimestamp("settlement_available_at").toInstant()))
				.list();

		var disputes = jdbc.sql(OPEN_DISPUTES + "order by opened_at desc, id desc limit 50\n")
				.query((row, ignored) -> new AdminCommercialDiscrepancyResponse.DisputeDiscrepancy(
						row.getObject("id", UUID.class),
						row.getObject("appointment_id", UUID.class),
						row.getString("opened_by_role"),
						row.getString("reason_code"),
						row.getString("status"),
						row.getString("resolution_outcome"),
						row.getTimestamp("opened_at").toInstant(),
						row.getTimestamp("eligible_until").toInstant()))
				.list();

		int totalWebhooks = count("select * from (\n" + WEBHOOK_RECEIPTS + ") receipts\n");
		int totalPayouts = count(PAYOUT_DISCREPANCIES);
		int totalHeld = count(HELD_EARNINGS);
		int totalDisputes = count(OPEN_DISPUTES);

		int total = totalWebhooks + totalPayouts + totalHeld + totalDisputes;
		return new AdminCommercialDiscrepancyResponse(clock.instant(), total, webhooks, payouts, heldEarnings, disputes);
	}

	// shortcut: counts wrap the list select so both share one predicate; run EXPLAIN on production-sized data if this admin report slows.
	private int count(String filteredRows) {
		return jdbc.sql("select count(*) from (\n" + filteredRows + ") filtered\n").query(Integer.class).single();
	}

	private static Instant instant(ResultSet row, String column) throws SQLException {
		var value = row.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}
}
