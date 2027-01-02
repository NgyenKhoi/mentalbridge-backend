package com.mentalbridge.consultation.billing;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PayosPaymentRepository {

	private final JdbcClient jdbc;

	PayosPaymentRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Claims the next status poll slot; returns the order code, or null when the payment is not due. */
	Long claimStatusPoll(UUID paymentId, OffsetDateTime next, OffsetDateTime now, OffsetDateTime reviewCutoff) {
		return jdbc.sql("""
				update payment_transaction set reconciliation_next_at=:next
				where id=:id and payment_provider='PAYOS' and status='PENDING'
				 and expires_at > :reviewCutoff
				 and (reconciliation_next_at is null or reconciliation_next_at<=:now)
				returning order_code
				""").param("next", next).param("now", now)
				.param("reviewCutoff", reviewCutoff)
				.param("id", paymentId).query(Long.class).optional().orElse(null);
	}

	void clearStatusPollFailure(UUID paymentId) {
		jdbc.sql("""
				update payment_transaction set reconciliation_failures=0, reconciliation_failure_code=null
				where id=:id and (reconciliation_failure_code is null
				 or reconciliation_failure_code='PAYOS_STATUS_UNAVAILABLE')
				""").param("id", paymentId).update();
	}

	void recordStatusPollFailure(UUID paymentId, OffsetDateTime now) {
		jdbc.sql("""
				update payment_transaction set reconciliation_failures=least(reconciliation_failures+1,10),
				 reconciliation_failure_code='PAYOS_STATUS_UNAVAILABLE',
				 reconciliation_next_at=:now + make_interval(secs => least(300,30*power(2,least(reconciliation_failures+1,4)))::int)
				where id=:id and status='PENDING'
				""").param("now", now).param("id", paymentId).update();
	}

	boolean isPendingPastReviewCutoff(UUID paymentId, OffsetDateTime reviewCutoff) {
		return jdbc.sql("""
				select exists(select 1 from payment_transaction where id=:id and payment_provider='PAYOS'
				 and status='PENDING' and expires_at<=:reviewCutoff)
				""").param("id", paymentId).param("reviewCutoff", reviewCutoff)
				.query(Boolean.class).single();
	}

	void lockKey(String key) {
		jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key,0))")
				.param("key", key).query(String.class).single();
	}

	void markReconciliation(UUID paymentId, String failureCode, OffsetDateTime now) {
		jdbc.sql("""
				update payment_transaction set reconciliation_failures=0,
				 reconciliation_failure_code=:failureCode, reconciliation_next_at=:now
				where id=:id
				""").param("failureCode", failureCode).param("now", now)
				.param("id", paymentId).update();
	}

	void recordReference(UUID paymentId, String reference) {
		jdbc.sql("update payment_transaction set payos_reference=:reference where id=:id")
				.param("reference", reference).param("id", paymentId).update();
	}

	/** Returns false when a receipt with the same deduplication key already exists. */
	boolean insertReceipt(UUID receiptId, String contract, String source, String dedup, long orderCode, long amount,
			String link, String reference, String payloadHash, OffsetDateTime now, String code, boolean success) {
		var inserted = jdbc.sql("""
				insert into payos_payment_webhook(id,contract_version,source,deduplication_key,order_code,
				 amount_minor,payment_link_id,reference,payload_sha256,signature_key_version,
				 signature_verified_at,processing_status,received_at,acknowledged_at,code,success)
				values(:id,:contract,:source,:dedup,:orderCode,:amount,:link,:reference,:hash,'v1',
				 :now,'RECEIVED',:now,:now,:code,:success)
				on conflict(deduplication_key) do nothing
				""").param("id", receiptId).param("contract", contract).param("source", source)
				.param("dedup", dedup).param("orderCode", orderCode).param("amount", amount)
				.param("link", link).param("reference", reference)
				.param("hash", payloadHash).param("now", now)
				.param("code", code).param("success", success).update();
		return inserted != 0;
	}

	void correlateReceipt(UUID receiptId, UUID paymentId) {
		jdbc.sql("update payos_payment_webhook set payment_id=:paymentId where id=:id")
				.param("paymentId", paymentId).param("id", receiptId).update();
	}

	long countOtherPaymentsWithReference(String reference, UUID paymentId) {
		return jdbc.sql("select count(*) from payment_transaction where payos_reference=:reference and id<>:id")
				.param("reference", reference).param("id", paymentId).query(Long.class).single();
	}

	boolean lockSubscriptionCurrent(UUID subscriptionId, OffsetDateTime now) {
		return jdbc.sql("""
				select status='ACTIVE' and current_period_end>:now from user_subscription where id=:id for update
				""").param("id", subscriptionId).param("now", now)
				.query(Boolean.class).single();
	}

	long countOtherPaymentsWithLink(String link, UUID paymentId) {
		return jdbc.sql("select count(*) from payment_transaction where payos_payment_link_id=:link and id<>:id")
				.param("link", link).param("id", paymentId).query(Long.class).single();
	}

	void bindLink(UUID paymentId, String link) {
		jdbc.sql("update payment_transaction set payos_payment_link_id=:link where id=:id and payos_payment_link_id is null")
				.param("link", link).param("id", paymentId).update();
	}

	void finishReceipt(UUID receiptId, String status, String failure, OffsetDateTime now) {
		jdbc.sql("""
				update payos_payment_webhook set processing_status=:status,failure_code=:failure,
				 processed_at=:now,acknowledged_at=:now where id=:id
				""").param("status", status).param("failure", failure).param("now", now)
				.param("id", receiptId).update();
	}

	void scheduleCancellation(UUID paymentId, String failureCode, OffsetDateTime next) {
		jdbc.sql("""
				update payment_transaction set reconciliation_failures=0,reconciliation_failure_code=:failureCode,
				 reconciliation_next_at=:next where id=:id
				""").param("failureCode", failureCode)
				.param("next", next).param("id", paymentId).update();
	}

	Long pendingOrderCode(UUID paymentId) {
		return jdbc.sql("select order_code from payment_transaction where id=:id and payment_provider='PAYOS' and status='PENDING'")
				.param("id", paymentId).query(Long.class).optional().orElse(null);
	}

	List<UUID> cancelledUpgradesAwaitingLinkClose(UUID subscriptionId) {
		return jdbc.sql("""
				select id from payment_transaction where subscription_id=:subscriptionId and purpose='UPGRADE'
				 and terminal_reason='CANCELLED' and reconciliation_failure_code='PAYOS_CANCEL_PENDING'
				""").param("subscriptionId", subscriptionId).query(UUID.class).list();
	}

	/** Claims the next cancellation retry slot; returns the order code, or null when no retry is due. */
	Long claimCancellationRetry(UUID paymentId, OffsetDateTime next, OffsetDateTime now, int limit) {
		return jdbc.sql("""
				update payment_transaction set reconciliation_next_at=:next
				where id=:id and payment_provider='PAYOS' and status='FAILED' and terminal_reason in ('EXPIRED','CANCELLED')
				 and reconciliation_failure_code in ('PAYOS_CANCEL_PENDING','PAYOS_CANCEL_UNAVAILABLE','PAYOS_REVIEW_DEADLINE')
				 and reconciliation_failures<:limit and reconciliation_next_at<=:now
				returning order_code
				""").param("next", next).param("now", now)
				.param("id", paymentId).param("limit", limit).query(Long.class).optional().orElse(null);
	}

	void recordCancellationClosed(UUID paymentId, String reviewDeadline) {
		jdbc.sql("""
				update payment_transaction set reconciliation_failures=0,
				 reconciliation_failure_code=case when reconciliation_failure_code=:reviewDeadline then :reviewDeadline else null end,
				 reconciliation_next_at=null where id=:id
				""").param("reviewDeadline", reviewDeadline).param("id", paymentId).update();
	}

	void recordCancellationFailure(UUID paymentId, int limit, String reviewDeadline, OffsetDateTime now) {
		jdbc.sql("""
				update payment_transaction set reconciliation_failures=least(reconciliation_failures+1,:limit),
				 reconciliation_failure_code=case when reconciliation_failure_code=:reviewDeadline then :reviewDeadline
				 when reconciliation_failures+1>=:limit
				 then 'PAYOS_CANCEL_REQUIRES_REVIEW' else 'PAYOS_CANCEL_UNAVAILABLE' end,
				 reconciliation_next_at=:now + make_interval(secs => least(300,30*power(2,least(reconciliation_failures+1,4)))::int)
				where id=:id
				""").param("limit", limit).param("reviewDeadline", reviewDeadline)
				.param("now", now)
				.param("id", paymentId).update();
	}
}
