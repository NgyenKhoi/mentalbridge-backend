package com.mentalbridge.consultation.billing;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PaymentSettlementRepository {

	private static final String PAYMENT_SELECT = """
			select pt.id, pt.subscription_id, pt.target_plan_version_id, pt.momo_request_id,
			 pt.amount_minor, pt.status, pt.purpose, pt.expires_at, pt.momo_response_time_epoch_ms,
			 pt.payment_provider, pt.order_code, pt.payos_payment_link_id, s.user_id,
			 s.status as subscription_status
			from payment_transaction pt join user_subscription s on s.id=pt.subscription_id
			""";
	private final JdbcClient jdbc;

	PaymentSettlementRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<UUID> ownerOfPayment(UUID paymentId) {
		return owner("pt.id=:id", "id", paymentId);
	}

	Optional<UUID> ownerOfPayosOrder(long orderCode) {
		return owner("pt.payment_provider='PAYOS' and pt.order_code=:code", "code", orderCode);
	}

	Optional<UUID> ownerOfMomoOrder(String orderId) {
		return owner("pt.payment_provider in ('MOMO','FAKE') and pt.momo_order_id=:id", "id", orderId);
	}

	private Optional<UUID> owner(String predicate, String parameter, Object value) {
		return jdbc.sql("""
				select s.user_id from payment_transaction pt
				join user_subscription s on s.id=pt.subscription_id where
				""" + predicate).param(parameter, value).query(UUID.class).optional();
	}

	PaymentSettlementService.Payment lockPayment(UUID paymentId) {
		return jdbc.sql(PAYMENT_SELECT + " where pt.id=:id for update of pt")
				.param("id", paymentId).query(this::payment).optional().orElse(null);
	}

	PaymentSettlementService.Payment lockPayosPayment(long orderCode) {
		return jdbc.sql(PAYMENT_SELECT + " where pt.payment_provider='PAYOS' and pt.order_code=:code for update of pt")
				.param("code", orderCode).query(this::payment).optional().orElse(null);
	}

	PaymentSettlementService.Payment lockMomoPayment(String orderId) {
		return jdbc.sql(PAYMENT_SELECT + " where pt.payment_provider in ('MOMO','FAKE') and pt.momo_order_id=:id for update of pt")
				.param("id", orderId).query(this::payment).optional().orElse(null);
	}

	int markPaymentSucceeded(UUID paymentId, OffsetDateTime now) {
		return jdbc.sql("""
				update payment_transaction set status='SUCCEEDED', terminal_reason=null, paid_at=:now,
				  updated_at=:now, version=version+1 where id=:id and status='PENDING'
				   and (payment_provider='PAYOS' or expires_at>:now)
				""").param("now", now).param("id", paymentId).update();
	}

	void applyPendingUpgrade(UUID paymentId, OffsetDateTime now) {
		jdbc.sql("""
				update subscription_upgrade set status='APPLIED', applied_at=:now, updated_at=:now, version=version+1
				where payment_id=:paymentId and status='PENDING_PAYMENT'
				""").param("now", now).param("paymentId", paymentId).update();
	}

	int activateSubscription(UUID subscriptionId, UUID planVersionId, OffsetDateTime now, OffsetDateTime periodEnd,
			String expectedStatus) {
		return jdbc.sql("""
				update user_subscription set plan_version_id=:planVersionId, status='ACTIVE',
				 current_period_start=:now, current_period_end=:periodEnd, ended_at=null,
				 updated_at=:now, version=version+1 where id=:id and status=:expectedStatus
				""").param("planVersionId", planVersionId).param("now", now)
				.param("periodEnd", periodEnd).param("id", subscriptionId)
				.param("expectedStatus", expectedStatus).update();
	}

	void recordActivation(UUID subscriptionId, String fromStatus, String reason, OffsetDateTime now) {
		jdbc.sql("""
				insert into subscription_status_history (id, subscription_id, from_status, to_status, reason_code, changed_at)
				values (:id, :subscriptionId, :fromStatus, 'ACTIVE', :reason, :now)
				""").param("id", UUID.randomUUID()).param("subscriptionId", subscriptionId)
				.param("fromStatus", fromStatus).param("reason", reason).param("now", now).update();
	}

	void grantPaidEntitlement(UUID userId, String planCode, UUID subscriptionId, OffsetDateTime now,
			OffsetDateTime periodEnd) {
		jdbc.sql("""
				insert into current_service_entitlement (account_id, package_code, source, source_reference,
				 established_by, effective_from, effective_until, policy_version, created_at, updated_at, version)
				values (:userId, :planCode, 'PAID', :source, null, :now, :periodEnd, 'service-entitlement-v1', :now, :now, 0)
				on conflict (account_id) do update set package_code=excluded.package_code, source='PAID',
				 source_reference=excluded.source_reference, established_by=null, effective_from=excluded.effective_from,
				 effective_until=excluded.effective_until, policy_version=excluded.policy_version,
				 updated_at=excluded.updated_at, version=current_service_entitlement.version+1
				""").param("userId", userId).param("planCode", planCode)
				.param("source", subscriptionId.toString()).param("now", now)
				.param("periodEnd", periodEnd).update();
	}

	int markPaymentFailed(UUID paymentId, String terminalReason, OffsetDateTime now) {
		return jdbc.sql("""
				update payment_transaction set status='FAILED', terminal_reason=:reason, failed_at=:now,
				 updated_at=:now, version=version+1 where id=:id and status='PENDING'
				""").param("reason", terminalReason).param("now", now).param("id", paymentId).update();
	}

	void closePendingUpgrade(UUID paymentId, String status, OffsetDateTime now) {
		jdbc.sql("""
				update subscription_upgrade set status=:status, updated_at=:now, version=version+1
				where payment_id=:paymentId and status='PENDING_PAYMENT'
				""").param("status", status).param("now", now).param("paymentId", paymentId).update();
	}

	void endPendingSubscription(UUID subscriptionId, String reason, OffsetDateTime now) {
		jdbc.sql("""
				update user_subscription set status='ENDED', ended_at=:now, updated_at=:now, version=version+1
				where id=:id and status='PENDING_PAYMENT'
				""").param("now", now).param("id", subscriptionId).update();
		jdbc.sql("""
				insert into subscription_status_history (id, subscription_id, from_status, to_status, reason_code, changed_at)
				values (:id, :subscriptionId, 'PENDING_PAYMENT', 'ENDED', :reason, :now)
				""").param("id", UUID.randomUUID()).param("subscriptionId", subscriptionId)
				.param("reason", reason).param("now", now).update();
	}

	Plan plan(UUID id) {
		return jdbc.sql("""
				select id, plan_code, billing_period_months from subscription_plan_version where id=:id and currency='VND'
				""").param("id", id).query((row, ignored) -> new Plan(row.getObject("id", UUID.class),
				row.getString("plan_code"), row.getInt("billing_period_months"))).single();
	}

	private PaymentSettlementService.Payment payment(java.sql.ResultSet row, int ignored) throws java.sql.SQLException {
		return new PaymentSettlementService.Payment(row.getObject("id", UUID.class), row.getObject("subscription_id", UUID.class),
				row.getObject("target_plan_version_id", UUID.class), row.getString("momo_request_id"),
				row.getLong("amount_minor"), row.getString("status"), row.getString("purpose"),
				row.getTimestamp("expires_at").toInstant(), nullableLong(row, "momo_response_time_epoch_ms"),
				row.getObject("user_id", UUID.class), row.getString("payment_provider"),
				nullableLong(row, "order_code"), row.getString("payos_payment_link_id"),
				row.getString("subscription_status"));
	}

	private Long nullableLong(java.sql.ResultSet row, String column) throws java.sql.SQLException {
		var value = row.getObject(column);
		return value == null ? null : ((Number) value).longValue();
	}

	record Plan(UUID id, String planCode, int billingMonths) { }
}
