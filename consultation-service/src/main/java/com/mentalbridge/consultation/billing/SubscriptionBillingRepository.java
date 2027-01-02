package com.mentalbridge.consultation.billing;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SubscriptionBillingRepository {

	private final JdbcClient jdbc;

	SubscriptionBillingRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	List<PlanCatalogueResponse.Plan> catalogue(OffsetDateTime now, Function<String, List<String>> upgrades) {
		return jdbc.sql("""
				select v.id, v.plan_code, v.version, p.display_name, v.currency, v.price_minor,
				       v.billing_period_months, v.consultation_credits_per_period,
				       v.max_active_reservations, v.credit_value_minor, v.ai_quota_code,
				       v.support_plan_enabled, v.effective_from, v.pricing_policy_version
				from subscription_plan_version v join subscription_plan p on p.code=v.plan_code
				where v.effective_from <= :now and (v.retired_at is null or v.retired_at > :now)
				order by p.sort_order
				""").param("now", now).query((row, ignored) -> new PlanCatalogueResponse.Plan(
				row.getObject("id", UUID.class), row.getString("plan_code"), row.getString("version"),
				row.getString("display_name"), row.getString("currency"), row.getString("pricing_policy_version"), row.getLong("price_minor"),
				row.getInt("billing_period_months"), row.getInt("consultation_credits_per_period"),
				row.getInt("max_active_reservations"), row.getLong("credit_value_minor"),
				row.getString("ai_quota_code"), row.getBoolean("support_plan_enabled"),
				entitlements(row.getObject("id", UUID.class)), upgrades.apply(row.getString("plan_code")),
				row.getTimestamp("effective_from").toInstant())).list();
	}

	private List<String> entitlements(UUID planVersionId) {
		return jdbc.sql("select entitlement_code from subscription_plan_entitlement where plan_version_id=:id order by entitlement_code")
				.param("id", planVersionId).query(String.class).list();
	}

	PreparedIdentity preparedIdentity(UUID paymentId) {
		return jdbc.sql("select momo_order_id, momo_request_id, order_code from payment_transaction where id=:id")
				.param("id", paymentId).query((row, ignored) -> new PreparedIdentity(row.getString(1),
				row.getString(2), row.getObject(3, Long.class))).single();
	}

	void recordCheckout(UUID paymentId, String url, String qr, String link, String payload, String bin, String account,
			String name, String description, OffsetDateTime now) {
		jdbc.sql("""
				update payment_transaction set checkout_url=:url, qr_code_url=:qr,
				 payos_payment_link_id=coalesce(payos_payment_link_id,:link), qr_code=:payload,
				 bank_bin=:bin, bank_account_number=:account, bank_account_name=:name,
				 payment_description=:description, updated_at=:now, version=version+1
				where id=:id and checkout_url is null and qr_code is null
				 and (payos_payment_link_id is null or payos_payment_link_id=:link)
				""").param("url", url).param("qr", qr)
				.param("link", link).param("payload", payload)
				.param("bin", bin).param("account", account)
				.param("name", name).param("description", description)
				.param("now", now).param("id", paymentId).update();
	}

	long countPendingPurchases(UUID userId) {
		return jdbc.sql("select count(*) from user_subscription where user_id=:userId and status='PENDING_PAYMENT'")
				.param("userId", userId).query(Long.class).single();
	}

	Optional<String> projectedEntitlement(UUID userId, OffsetDateTime now) {
		return jdbc.sql("""
				select package_code from current_service_entitlement
				where account_id=:userId and effective_from <= :now and effective_until > :now
				""").param("userId", userId).param("now", now).query(String.class).optional();
	}

	void lockCheckout(UUID userId) {
		jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:lockKey, 0))")
				.param("lockKey", "subscription-checkout:" + userId).query(String.class).single();
	}

	List<UUID> ownersWithDueSubscriptions(OffsetDateTime now) {
		return jdbc.sql("""
				select s.user_id from user_subscription s
				where s.status='ACTIVE' and s.current_period_end<=:now
				and not exists(select 1 from subscription_upgrade u where u.subscription_id=s.id and u.status='PENDING_PAYMENT')
				limit 100
				""").param("now", now).query(UUID.class).list();
	}

	boolean hasDueSubscriptionWithPendingUpgrade(UUID userId, OffsetDateTime now) {
		return jdbc.sql("""
				select exists(select 1 from user_subscription s join subscription_upgrade u on u.subscription_id=s.id
				where s.user_id=:userId and s.status='ACTIVE' and s.current_period_end<=:now
				and u.status='PENDING_PAYMENT')
				""").param("userId", userId).param("now", now).query(Boolean.class).single();
	}

	List<UUID> endDueSubscriptions(UUID userId, OffsetDateTime now) {
		return jdbc.sql("""
				update user_subscription set status='ENDED', ended_at=current_period_end, updated_at=:now, version=version+1
				where user_id=:userId and status='ACTIVE' and current_period_end<=:now returning id
				""").param("userId", userId).param("now", now).query(UUID.class).list();
	}

	void recordPeriodEnded(UUID subscriptionId, OffsetDateTime now) {
		jdbc.sql("""
				insert into subscription_status_history (id, subscription_id, from_status, to_status, reason_code, changed_at)
				values (:id, :subscriptionId, 'ACTIVE', 'ENDED', 'PERIOD_ENDED', :now)
				""").param("id", UUID.randomUUID()).param("subscriptionId", subscriptionId)
				.param("now", now).update();
	}

	List<UUID> recentPaymentIds(UUID userId, int limit) {
		return jdbc.sql("""
				select pt.id from payment_transaction pt join user_subscription s on s.id=pt.subscription_id
				where s.user_id=:userId order by pt.created_at desc, pt.id desc limit :limit
				""").param("userId", userId).param("limit", limit).query(UUID.class).list();
	}

	List<UUID> duePendingCheckouts(OffsetDateTime now, OffsetDateTime reviewCutoff) {
		return jdbc.sql("""
				select id from payment_transaction
				where (status='PENDING' and ((payment_provider<>'PAYOS' and expires_at<=:now)
				 or (payment_provider='PAYOS' and (expires_at<=:reviewCutoff
				  or reconciliation_next_at is null or reconciliation_next_at<=:now))))
				 or (payment_provider='PAYOS' and status='FAILED' and terminal_reason in ('EXPIRED','CANCELLED')
				  and reconciliation_failure_code in ('PAYOS_CANCEL_PENDING','PAYOS_CANCEL_UNAVAILABLE','PAYOS_REVIEW_DEADLINE')
				  and reconciliation_next_at<=:now)
				order by case when payment_provider='PAYOS' and status='PENDING'
				 then case when expires_at<=:reviewCutoff then expires_at
				  else coalesce(reconciliation_next_at,expires_at) end
				 else expires_at end,id limit 100
				""").param("now", now)
				.param("reviewCutoff", reviewCutoff)
				.query(UUID.class).list();
	}

	String paymentProvider(UUID paymentId) {
		return jdbc.sql("select payment_provider from payment_transaction where id=:id")
				.param("id", paymentId).query(String.class).single();
	}

	void insertPendingPurchase(UUID subscriptionId, UUID userId, UUID planVersionId, String idempotencyKey,
			OffsetDateTime now) {
		jdbc.sql("""
				insert into user_subscription (id, user_id, plan_version_id, status, idempotency_key,
				 created_at, updated_at) values (:id, :userId, :planVersionId, 'PENDING_PAYMENT', :key, :now, :now)
				""").param("id", subscriptionId).param("userId", userId).param("planVersionId", planVersionId)
				.param("key", idempotencyKey).param("now", now).update();
		jdbc.sql("""
				insert into subscription_status_history (id, subscription_id, from_status, to_status, reason_code, changed_at)
				values (:id, :subscriptionId, null, 'PENDING_PAYMENT', 'PURCHASE_CHECKOUT_CREATED', :now)
				""").param("id", UUID.randomUUID()).param("subscriptionId", subscriptionId)
				.param("now", now).update();
	}

	Optional<UUID> pendingUpgradePayment(UUID subscriptionId) {
		return jdbc.sql("""
				select pt.id from subscription_upgrade u join payment_transaction pt on pt.id=u.payment_id
				where u.subscription_id=:subscriptionId and u.status='PENDING_PAYMENT'
				""").param("subscriptionId", subscriptionId).query(UUID.class).optional();
	}

	long availableCreditValue(UUID userId, UUID subscriptionId) {
		return jdbc.sql("""
				select coalesce(sum(p.credit_allocation_minor), 0) from service_credit c
				join service_credit_period p on p.id=c.period_id
				where p.account_id=:userId and p.source_reference=:source and c.state='AVAILABLE'
				""").param("userId", userId).param("source", subscriptionId.toString())
				.query(Long.class).single();
	}

	void insertUpgrade(UUID upgradeId, UUID subscriptionId, UUID fromVersion, UUID toVersion, UUID paymentId,
			OffsetDateTime periodStart, OffsetDateTime periodEnd, long totalSeconds, long remainingSeconds,
			long featureValue, long creditValue, long offset, long due, String idempotencyKey, OffsetDateTime now,
			OffsetDateTime expiresAt, String pricingPolicy) {
		jdbc.sql("""
				insert into subscription_upgrade (id, subscription_id, from_plan_version_id, to_plan_version_id,
				 payment_id, old_period_start, old_period_end, total_period_seconds, remaining_period_seconds,
				 remaining_feature_value_minor, available_credit_value_minor, offset_minor, amount_due_minor,
				 currency, status, idempotency_key, quoted_at, quote_expires_at, created_at, updated_at, pricing_policy_version)
				values (:id, :subscriptionId, :fromVersion, :toVersion, :paymentId, :periodStart, :periodEnd,
				 :totalSeconds, :remainingSeconds, :featureValue, :creditValue, :offset, :due, 'VND',
				 'PENDING_PAYMENT', :key, :now, :expiresAt, :now, :now, :pricingPolicy)
				""").param("id", upgradeId).param("subscriptionId", subscriptionId)
				.param("fromVersion", fromVersion).param("toVersion", toVersion)
				.param("paymentId", paymentId).param("periodStart", periodStart)
				.param("periodEnd", periodEnd).param("totalSeconds", totalSeconds)
				.param("remainingSeconds", remainingSeconds).param("featureValue", featureValue)
				.param("creditValue", creditValue).param("offset", offset).param("due", due)
				.param("key", idempotencyKey).param("now", now)
				.param("expiresAt", expiresAt)
				.param("pricingPolicy", pricingPolicy).update();
	}

	void attachAvailableCredits(UUID upgradeId, UUID userId, UUID subscriptionId) {
		jdbc.sql("""
				insert into subscription_upgrade_credit (upgrade_id, credit_id, allocated_value_minor)
				select :upgradeId, c.id, p.credit_allocation_minor from service_credit c
				join service_credit_period p on p.id=c.period_id
				where p.account_id=:userId and p.source_reference=:source and c.state='AVAILABLE'
				""").param("upgradeId", upgradeId).param("userId", userId)
				.param("source", subscriptionId.toString()).update();
	}

	long nextOrderCode() {
		return jdbc.sql("select nextval('payment_order_code_seq')").query(Long.class).single();
	}

	void insertPayment(UUID paymentId, UUID subscriptionId, UUID planVersionId, String provider, String orderId,
			String requestId, Long orderCode, long amount, String purpose, String idempotencyKey,
			OffsetDateTime expiresAt, OffsetDateTime now) {
		jdbc.sql("""
				insert into payment_transaction (id, subscription_id, target_plan_version_id, payment_provider,
				 momo_order_id, momo_request_id, order_code, amount_minor, currency, status, purpose, idempotency_key,
				 expires_at, checkout_url, qr_code_url, created_at, updated_at)
				values (:id, :subscriptionId, :planVersionId, :provider, :orderId, :requestId, :orderCode, :amount,
				 'VND', 'PENDING', :purpose, :key, :expiresAt, :checkoutUrl, :qrCodeUrl, :now, :now)
				""").param("id", paymentId).param("subscriptionId", subscriptionId)
				.param("planVersionId", planVersionId).param("provider", provider)
				.param("orderId", orderId)
				.param("requestId", requestId)
				.param("orderCode", orderCode).param("amount", amount)
				.param("purpose", purpose).param("key", idempotencyKey)
				.param("expiresAt", expiresAt).param("checkoutUrl", null)
				.param("qrCodeUrl", null).param("now", now).update();
	}

	Optional<UUID> paymentIdByUserAndKey(UUID userId, String key) {
		return jdbc.sql("""
				select pt.id from payment_transaction pt join user_subscription s on s.id=pt.subscription_id
				where s.user_id=:userId and pt.idempotency_key=:key
				""").param("userId", userId).param("key", key).query(UUID.class).optional();
	}

	Optional<UUID> ownedPaymentId(UUID userId, UUID paymentId) {
		return jdbc.sql("""
				select pt.id from payment_transaction pt join user_subscription s on s.id=pt.subscription_id
				where pt.id=:paymentId and s.user_id=:userId
				""").param("paymentId", paymentId).param("userId", userId).query(UUID.class).optional();
	}

	PaymentResponse payment(UUID paymentId) {
		return jdbc.sql("""
				select pt.id, pt.subscription_id, pt.target_plan_version_id, v.plan_code, v.version, v.pricing_policy_version,
				 pt.purpose, pt.payment_provider, pt.status, pt.amount_minor, pt.currency,
				 pt.checkout_url, pt.qr_code_url, pt.expires_at, pt.created_at, pt.paid_at, pt.failed_at,
				 pt.qr_code,pt.bank_bin,pt.bank_account_number,pt.bank_account_name,pt.payment_description,pt.terminal_reason
				from payment_transaction pt join subscription_plan_version v on v.id=pt.target_plan_version_id
				where pt.id=:id
				""").param("id", paymentId).query((row, ignored) -> new PaymentResponse(
				row.getObject("id", UUID.class), row.getObject("subscription_id", UUID.class),
				row.getObject("target_plan_version_id", UUID.class), row.getString("plan_code"),
				row.getString("version"), row.getString("pricing_policy_version"), row.getString("purpose"), row.getString("payment_provider"),
				row.getString("status"), row.getLong("amount_minor"), row.getString("currency"),
				row.getString("checkout_url"), row.getString("qr_code_url"), row.getTimestamp("expires_at").toInstant(),
				row.getTimestamp("created_at").toInstant(), instant(row, "paid_at"), instant(row, "failed_at"), row.getString("qr_code"), row.getString("bank_bin"),
				row.getString("bank_account_number"), row.getString("bank_account_name"), row.getString("payment_description"),
				row.getLong("amount_minor"), row.getTimestamp("expires_at").toInstant(), row.getString("terminal_reason"))).single();
	}

	CurrentSubscription lockCurrentSubscription(UUID userId, OffsetDateTime now) {
		return jdbc.sql("""
				select s.id, s.user_id, s.plan_version_id, v.plan_code, v.non_consultation_value_minor, v.pricing_policy_version,
				 s.current_period_start, s.current_period_end from user_subscription s
				join subscription_plan_version v on v.id=s.plan_version_id
				where s.user_id=:userId and s.status='ACTIVE' and s.current_period_end > :now for update
				""").param("userId", userId).param("now", now).query((row, ignored) -> new CurrentSubscription(
				row.getObject("id", UUID.class), row.getObject("user_id", UUID.class),
				row.getObject("plan_version_id", UUID.class), row.getString("plan_code"), row.getString("pricing_policy_version"),
				row.getLong("non_consultation_value_minor"), row.getTimestamp("current_period_start").toInstant(),
				row.getTimestamp("current_period_end").toInstant())).optional().orElse(null);
	}

	Optional<Plan> activePlan(UUID id, OffsetDateTime now) {
		return jdbc.sql("""
				select id, plan_code, version, pricing_policy_version, price_minor, non_consultation_value_minor,
				 consultation_credits_per_period, credit_value_minor from subscription_plan_version
				where id=:id and currency='VND' and effective_from <= :now and (retired_at is null or retired_at > :now)
				""").param("id", id).param("now", now).query((row, ignored) -> new Plan(
				row.getObject("id", UUID.class), row.getString("plan_code"), row.getString("version"), row.getString("pricing_policy_version"),
				row.getLong("price_minor"), row.getLong("non_consultation_value_minor"),
				row.getInt("consultation_credits_per_period"), row.getLong("credit_value_minor"))).optional();
	}

	private static Instant instant(java.sql.ResultSet row, String column) throws java.sql.SQLException {
		var value = row.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}

	record Plan(UUID id, String planCode, String version, String pricingPolicyVersion, long priceMinor,
			long nonConsultationValueMinor, int credits, long creditValueMinor) { }

	record CurrentSubscription(UUID id, UUID userId, UUID planVersionId, String planCode,
			String pricingPolicyVersion, long nonConsultationValueMinor, Instant periodStart, Instant periodEnd) { }

	record PreparedIdentity(String orderId, String requestId, Long orderCode) { }
}
