package com.mentalbridge.consultation.billing;

import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class MomoPaymentIpnRepository {

	private final JdbcClient jdbc;

	MomoPaymentIpnRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	void lockReference(long transId) {
		jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key,0))")
				.param("key", "momo-reference:" + transId).query(String.class).single();
	}

	long countOtherPaymentsWithTransId(long transId, UUID paymentId) {
		return jdbc.sql("""
				select count(*) from payment_transaction where momo_trans_id=:transId and id<>:paymentId
				""").param("transId", transId).param("paymentId", paymentId)
				.query(Long.class).single();
	}

	void correlateReceipt(UUID receiptId, UUID paymentId) {
		jdbc.sql("update momo_payment_ipn set payment_id=:paymentId where id=:id")
				.param("paymentId", paymentId).param("id", receiptId).update();
	}

	void recordTransId(UUID paymentId, long transId) {
		jdbc.sql("update payment_transaction set momo_trans_id=:transId where id=:id")
				.param("transId", transId).param("id", paymentId).update();
	}

	void updateProviderFacts(UUID paymentId, int resultCode, String payType, long responseTime,
			OffsetDateTime occurredAt, OffsetDateTime now) {
		jdbc.sql("""
				update payment_transaction set momo_result_code=:resultCode, momo_pay_type=:payType,
				 momo_response_time_epoch_ms=:responseTime, provider_occurred_at=:occurredAt,
				 updated_at=:now, version=version+1 where id=:id
				""").param("resultCode", resultCode).param("payType", payType)
				.param("responseTime", responseTime).param("occurredAt", occurredAt)
				.param("now", now).param("id", paymentId).update();
	}

	/** Returns false when a receipt with the same deduplication key already exists. */
	boolean insertReceipt(UUID id, UUID paymentId, String contract, String dedup, MomoPaymentIpnService.Ipn ipn,
			String orderInfoHash, String extraHash, OffsetDateTime occurredAt, String optional, String payloadHash,
			String keyVersion, OffsetDateTime now, String status, String failure, OffsetDateTime processedAt) {
		return jdbc.sql("""
				insert into momo_payment_ipn (id, payment_id, contract_version, deduplication_key, partner_code,
				 order_id, request_id, amount_minor, currency, order_info_sha256, order_type, trans_id,
				 result_code, result_message, pay_type, response_time_epoch_ms, extra_data_sha256,
				 provider_occurred_at, safe_optional_details, payload_sha256, signature_key_version,
				 signature_verified_at, processing_status, failure_code, received_at, processed_at, acknowledged_at)
				values (:id, :paymentId, :contract, :dedup, :partner, :orderId, :requestId, :amount, 'VND',
				 :orderInfoHash, :orderType, :transId, :resultCode, :message, :payType, :responseTime,
				 :extraHash, :occurredAt, cast(:optional as jsonb), :payloadHash, :keyVersion, :now,
					 :status, :failure, :now, :processedAt, :acknowledgedAt)
				on conflict (deduplication_key) do nothing
				""").param("id", id).param("paymentId", paymentId).param("contract", contract)
				.param("dedup", dedup).param("partner", ipn.partnerCode()).param("orderId", ipn.orderId())
				.param("requestId", ipn.requestId()).param("amount", ipn.amount())
				.param("orderInfoHash", orderInfoHash).param("orderType", ipn.orderType())
				.param("transId", ipn.transId()).param("resultCode", ipn.resultCode()).param("message", ipn.message())
				.param("payType", ipn.payType()).param("responseTime", ipn.responseTime())
				.param("extraHash", extraHash).param("occurredAt", occurredAt)
				.param("optional", optional).param("payloadHash", payloadHash)
				.param("keyVersion", keyVersion).param("now", now)
				.param("status", status).param("failure", failure)
				.param("processedAt", processedAt)
				.param("acknowledgedAt", now).update() > 0;
	}

	void finishReceipt(UUID id, String status, String failure, OffsetDateTime now) {
		jdbc.sql("""
				update momo_payment_ipn set processing_status=:status, failure_code=:failure,
				 processed_at=:now, acknowledged_at=:now where id=:id
				""").param("status", status).param("failure", failure).param("now", now)
				.param("id", id).update();
	}
}
