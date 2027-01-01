package com.mentalbridge.consultation.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mentalbridge.consultation.ConsultationTestProperties;
import com.mentalbridge.consultation.TestcontainersConfiguration;
import com.mentalbridge.consultation.shared.ApiException;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class SubscriptionBillingIntegrationTests extends ConsultationTestProperties {

	private static final UUID PLUS = UUID.fromString("62200000-0000-4000-8000-000000000002");
	private static final UUID PREMIUM = UUID.fromString("62200000-0000-4000-8000-000000000003");
	private static final String PARTNER = "MOMO_TEST_PARTNER";
	private static final String ACCESS_KEY = "test-payment-access-key";
	private static final String SECRET_KEY = "test-payment-secret-key";

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired ObjectMapper json;
	@Autowired SubscriptionBillingService billing;
	@org.springframework.test.context.bean.override.mockito.MockitoSpyBean CollectPaymentGateway checkoutGateway;
	@org.springframework.test.context.bean.override.mockito.MockitoSpyBean java.time.Clock clock;
	@Autowired com.mentalbridge.consultation.credits.ServiceCreditService credits;

	@BeforeEach
	void sandboxCatalogue() {
		keepMigrationCatalogueWindowsOutsideClockSkew(jdbc);
	}

	@Test
	void providerTimeoutLeavesOneCommittedPaymentAndReplayNeverResendsTheCharge() throws Exception {
		var userId = UUID.randomUUID();
		var commandKey = key("provider-timeout");
		org.mockito.Mockito.doAnswer(invocation -> {
			assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
			assertThat(billing.history(userId).items()).hasSize(1);
			throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
					"MOMO_CHECKOUT_UNAVAILABLE", "MoMo checkout is unavailable");
		}).when(checkoutGateway).create(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(java.time.Instant.class));
		assertThatThrownBy(() -> billing.checkout(userId, PLUS, commandKey)).isInstanceOf(ApiException.class);
		var pending = billing.checkout(userId, PLUS, commandKey);
		assertThat(pending.status()).isEqualTo("PENDING");
		assertThat(pending.checkoutUrl()).isNull();
		assertThat(pending.qrCodeUrl()).isNull();
		assertThat(billing.history(userId).items()).hasSize(1);
		assertServiceCreditAccess(userId, "FREE", "DEFAULT_FREE", false);
		org.mockito.Mockito.verify(checkoutGateway).create(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(java.time.Instant.class));
		var callback = fixture(pending.paymentId(), 0, Instant.now().toEpochMilli(), Math.abs((long) UUID.randomUUID().hashCode()) + 1);
		sign(callback);
		postIpn(callback, 204);
		postIpn(callback, 204);
		assertThat(billing.payment(userId, pending.paymentId()).status()).isEqualTo("SUCCEEDED");
		assertServiceCreditAccess(userId, "PLUS", "ACTIVE", true);
		assertThat(credits.current(userId).balance().available()).isEqualTo(4);
	}

	@Test
	void adminReadsCanonicalPaymentFactsWithoutCheckoutOrCustomerSecrets() throws Exception {
		var userId = UUID.randomUUID();
		var payment = billing.checkout(userId, PLUS, key("admin-view"));
		mvc.perform(get("/api/v1/admin/payments")).andExpect(status().isUnauthorized());
		mvc.perform(get("/api/v1/admin/payments").with(user(userId))).andExpect(status().isForbidden());
		mvc.perform(get("/api/v1/admin/payments").with(role(UUID.randomUUID(), "ROLE_SPECIALIST")))
				.andExpect(status().isForbidden());
		var result = mvc.perform(get("/api/v1/admin/payments").with(role(UUID.randomUUID(), "ROLE_ADMIN")))
				.andExpect(status().isOk()).andReturn();
		var items = json.readTree(result.getResponse().getContentAsByteArray()).get("items");
		var found = java.util.stream.StreamSupport.stream(items.spliterator(), false)
				.filter(item -> item.get("paymentId").asText().equals(payment.paymentId().toString())).findFirst().orElseThrow();
		assertThat(found.get("subscriptionId").asText()).isEqualTo(payment.subscriptionId().toString());
		assertThat(found.get("amountVnd").asLong()).isEqualTo(5_000);
		assertThat(found.get("pricingPolicyVersion").asText()).isEqualTo("sandbox-full-price-v1");
		assertThat(found.get("provider").asText()).isEqualTo("FAKE");
		assertThat(found.get("status").asText()).isEqualTo("PENDING");
		assertThat(found.has("checkoutUrl")).isFalse();
		assertThat(found.has("userAccountId")).isFalse();
	}

	@Test
	void preservesRetiredHistoricalPricesAndRejectsNewPurchaseOfThoseVersions() {
		var historical = UUID.fromString("51500000-0000-4000-8000-000000000002");
		assertThat(jdbc.sql("select price_minor from subscription_plan_version where id=:id")
				.param("id", historical).query(Long.class).single()).isEqualTo(1_390_000);
		assertThat(jdbc.sql("select pricing_policy_version from subscription_plan_version where id=:id")
				.param("id", historical).query(String.class).single()).isEqualTo("upgrade-offset-v1");
		assertThatThrownBy(() -> billing.checkout(UUID.randomUUID(), historical, key("retired")))
				.isInstanceOfSatisfying(ApiException.class,
						error -> assertThat(error.code()).isEqualTo("PLAN_VERSION_NOT_AVAILABLE"));
	}

	@Test
	void snapshotsPurchasedVersionAndAllocationAndNeverReprovisionsOnReload() throws Exception {
		var userId = UUID.randomUUID();
		var payment = billing.checkout(userId, PLUS, key("provenance"));
		var success = fixture(payment.paymentId(), 0, Instant.now().toEpochMilli(), 850001);
		sign(success);
		postIpn(success, 204);
		credits.current(userId);
		credits.current(userId);
		assertThat(jdbc.sql("select plan_version from service_credit_period where account_id=:id")
				.param("id", userId).query(String.class).single()).isEqualTo(PLUS.toString());
		assertThat(jdbc.sql("select credit_allocation_minor from service_credit_period where account_id=:id")
				.param("id", userId).query(Long.class).single()).isEqualTo(300_000);
		assertThat(jdbc.sql("select count(*) from service_credit_ledger where account_id=:id and event_type='PROVISIONED'")
				.param("id", userId).query(Long.class).single()).isEqualTo(4);
	}

	@Test
	void exposesOnlyTheAuthoritativeVersionedVndCatalogue() throws Exception {
		var userId = UUID.randomUUID();
		mvc.perform(get("/api/v1/service-plans").with(user(userId)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.checkoutEnabled").value(true))
				.andExpect(jsonPath("$.paymentProvider").value("FAKE"))
				.andExpect(jsonPath("$.plans.length()").value(3))
				.andExpect(jsonPath("$.plans[0].planCode").value("FREE"))
				.andExpect(jsonPath("$.plans[0].priceVnd").value(0))
				.andExpect(jsonPath("$.plans[0].consultationCredits").value(0))
				.andExpect(jsonPath("$.plans[0].maxActiveReservations").value(0))
				.andExpect(jsonPath("$.plans[1].planCode").value("PLUS"))
				.andExpect(jsonPath("$.plans[1].priceVnd").value(5_000))
				.andExpect(jsonPath("$.plans[1].pricingPolicyVersion").value("sandbox-full-price-v1"))
				.andExpect(jsonPath("$.plans[1].consultationCredits").value(4))
				.andExpect(jsonPath("$.plans[1].maxActiveReservations").value(2))
				.andExpect(jsonPath("$.plans[1].creditAllocationVnd").value(300_000))
				.andExpect(jsonPath("$.plans[1].allowedUpgrades[0]").value("PREMIUM"))
				.andExpect(jsonPath("$.plans[2].priceVnd").value(10_000))
				.andExpect(jsonPath("$.plans[2].consultationCredits").value(10))
				.andExpect(jsonPath("$.plans[2].maxActiveReservations").value(4));
		mvc.perform(get("/api/v1/service-plans")).andExpect(status().isUnauthorized());
		mvc.perform(get("/api/v1/service-plans").with(role(userId, "ROLE_SPECIALIST")))
				.andExpect(status().isForbidden());
	}

	@Test
	void signedSuccessActivatesPurchaseAndGrantsCreditsExactlyOnce() throws Exception {
		var userId = UUID.randomUUID();
		var commandKey = key("purchase");
		var payment = billing.checkout(userId, PLUS, commandKey);
		assertThat(payment.amountVnd()).isEqualTo(5_000);
		assertThat(payment.pricingPolicyVersion()).isEqualTo("sandbox-full-price-v1");
		assertThat(payment.provider()).isEqualTo("FAKE");
		assertThat(payment.checkoutUrl()).isNull();
        assertThat(payment.qrCode()).startsWith("MENTALBRIDGE:FAKE?").contains("amount=5000");
        assertThat(payment.bin()).isEqualTo("000000");
        assertThat(payment.accountNumber()).isEqualTo("SIMULATED");
        assertThat(payment.accountName()).isEqualTo("MentalBridge simulation");
        assertThat(payment.amount()).isEqualTo(payment.amountVnd());
        assertThat(payment.expiredAt()).isEqualTo(payment.expiresAt());
		assertThat(billing.checkout(userId, PLUS, commandKey)).isEqualTo(payment);
		assertServiceCreditAccess(userId, "FREE", "DEFAULT_FREE", false);

		var invalid = fixture(payment.paymentId(), 0, Instant.now().toEpochMilli(), 800001);
		invalid.put("signature", "0".repeat(64));
		mvc.perform(post("/internal/v1/payments/momo/ipn").contentType("application/json")
				.content(json.writeValueAsBytes(invalid))).andExpect(status().isUnauthorized());
		assertThat(receiptCount(payment.paymentId())).isZero();
		assertServiceCreditAccess(userId, "FREE", "DEFAULT_FREE", false);

		var success = fixture(payment.paymentId(), 0, Instant.now().plusSeconds(1).toEpochMilli(), 800002);
		success.put("paymentOption", "momo");
		success.put("userFee", 0);
		success.put("ignoredProviderField", "discarded");
		sign(success);
		postIpn(success, 204);
		postIpn(success, 204);

		assertThat(billing.payment(userId, payment.paymentId()).status()).isEqualTo("SUCCEEDED");
		assertServiceCreditAccess(userId, "PLUS", "ACTIVE", true);
		assertThat(receiptCount(payment.paymentId())).isOne();
		assertThat(jdbc.sql("select status from user_subscription where id=:id")
				.param("id", payment.subscriptionId()).query(String.class).single()).isEqualTo("ACTIVE");
		assertThat(jdbc.sql("select count(*) from service_credit c join service_credit_period p on p.id=c.period_id where p.account_id=:id")
				.param("id", userId).query(Long.class).single()).isEqualTo(4);
		assertThat(jdbc.sql("select count(*) from service_credit_ledger where account_id=:id and event_type='PROVISIONED'")
				.param("id", userId).query(Long.class).single()).isEqualTo(4);
	}

	@Test
	void returningPayerCanPurchaseAfterPaidPeriodEndsWithoutLosingOldCreditHistory() throws Exception {
		var userId = UUID.randomUUID();
		var first = billing.checkout(userId, PLUS, key("first-period"));
		var success = fixture(first.paymentId(), 0, Instant.now().toEpochMilli(), 880001);
		sign(success);
		postIpn(success, 204);
		assertThat(credits.current(userId).balance().available()).isEqualTo(4);
		org.mockito.Mockito.doReturn(Instant.now().plusSeconds(40L * 86_400)).when(clock).instant();
		assertThat(credits.current(userId).balance().available()).isZero();
		mvc.perform(get("/api/v1/admin/subscriptions/" + first.subscriptionId())
				.with(role(UUID.randomUUID(), "ROLE_ADMIN")))
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ENDED"));
		mvc.perform(get("/api/v1/admin/commercial/provenance")
				.param("subscriptionId", first.subscriptionId().toString())
				.with(role(UUID.randomUUID(), "ROLE_ADMIN")))
				.andExpect(status().isOk()).andExpect(jsonPath("$.subscriptions[0].status").value("ENDED"));
		var renewed = billing.checkout(userId, PLUS, key("next-period"));
		assertThat(renewed.status()).isEqualTo("PENDING");
		assertThat(renewed.subscriptionId()).isNotEqualTo(first.subscriptionId());
		assertThat(jdbc.sql("select status from user_subscription where id=:id")
				.param("id", first.subscriptionId()).query(String.class).single()).isEqualTo("ENDED");
		assertThat(jdbc.sql("select ended_at=current_period_end from user_subscription where id=:id")
				.param("id", first.subscriptionId()).query(Boolean.class).single()).isTrue();
		assertThat(jdbc.sql("select count(*) from service_credit_ledger where account_id=:id and event_type='PROVISIONED'")
				.param("id", userId).query(Long.class).single()).isEqualTo(4);
	}

	@Test
	void scheduledExpiryEndsTheSubscriptionAtTheInstantItsEntitlementEnds() throws Exception {
		var userId = UUID.randomUUID();
		var payment = billing.checkout(userId, PLUS, key("scheduled-expiry"));
		var success = fixture(payment.paymentId(), 0, Instant.now().toEpochMilli(), 880004);
		sign(success);
		postIpn(success, 204);
		billing.endDueSubscriptions();
		assertThat(jdbc.sql("select status from user_subscription where id=:id")
				.param("id", payment.subscriptionId()).query(String.class).single()).isEqualTo("ACTIVE");

		org.mockito.Mockito.doReturn(Instant.now().plusSeconds(40L * 86_400)).when(clock).instant();
		billing.endDueSubscriptions();
		billing.endDueSubscriptions();

		assertThat(jdbc.sql("""
				select s.status='ENDED' and s.ended_at=s.current_period_end and e.effective_until=s.ended_at
				from user_subscription s join current_service_entitlement e on e.source_reference=s.id::text where s.id=:id
				""").param("id", payment.subscriptionId()).query(Boolean.class).single()).isTrue();
		assertThat(jdbc.sql("""
				select count(*) from subscription_status_history
				where subscription_id=:id and to_status='ENDED' and reason_code='PERIOD_ENDED'
				""").param("id", payment.subscriptionId()).query(Long.class).single()).isOne();
		assertServiceCreditAccess(userId, "FREE", "EXPIRED", false);
	}

	@Test
	void checkoutUsesOneInstantWhenCurrentPeriodEndsDuringPreparation() throws Exception {
		var userId = UUID.randomUUID();
		var first = billing.checkout(userId, PLUS, key("boundary-first"));
		var success = fixture(first.paymentId(), 0, Instant.now().toEpochMilli(), 880003);
		sign(success);
		postIpn(success, 204);
		var periodEnd = Instant.now().plusSeconds(10).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
		jdbc.sql("update user_subscription set current_period_end=:periodEnd where id=:id")
				.param("periodEnd", java.time.OffsetDateTime.ofInstant(periodEnd, java.time.ZoneOffset.UTC))
				.param("id", first.subscriptionId()).update();
		org.mockito.Mockito.doReturn(periodEnd.minusMillis(1), periodEnd.minusMillis(1), periodEnd.plusMillis(1))
				.when(clock).instant();
		assertThatThrownBy(() -> billing.checkout(userId, PLUS, key("boundary-second")))
				.isInstanceOfSatisfying(ApiException.class,
					exception -> assertThat(exception.code()).isEqualTo("SUBSCRIPTION_PLAN_CHANGE_NOT_ALLOWED"));
		assertThat(jdbc.sql("select status from user_subscription where id=:id")
				.param("id", first.subscriptionId()).query(String.class).single()).isEqualTo("ACTIVE");
	}

	@Test
	void expiredPeriodWithPendingUpgradeWaitsForPaymentReconciliation() throws Exception {
		var userId = UUID.randomUUID();
		var first = billing.checkout(userId, PLUS, key("upgrade-before-expiry"));
		var success = fixture(first.paymentId(), 0, Instant.now().toEpochMilli(), 880002);
		sign(success);
		postIpn(success, 204);
		var upgrade = billing.checkout(userId, PREMIUM, key("pending-upgrade"));
		assertThat(upgrade.status()).isEqualTo("PENDING");
		org.mockito.Mockito.doReturn(Instant.now().plusSeconds(40L * 86_400)).when(clock).instant();
		assertThatThrownBy(() -> billing.checkout(userId, PLUS, key("renew-after-upgrade")))
				.isInstanceOfSatisfying(ApiException.class,
						error -> assertThat(error.code()).isEqualTo("SUBSCRIPTION_UPGRADE_PENDING"));
		billing.endDueSubscriptions();
		assertThat(jdbc.sql("select status from user_subscription where id=:id")
				.param("id", first.subscriptionId()).query(String.class).single()).isEqualTo("ACTIVE");
	}

	@Test
	void pendingFailureAndLaterSuccessKeepTheFirstTerminalOutcome() throws Exception {
		var userId = UUID.randomUUID();
		var payment = billing.checkout(userId, PLUS, key("finality"));
		var base = Instant.now().toEpochMilli();
		var pending = fixture(payment.paymentId(), 9000, base, 810001);
		sign(pending);
		postIpn(pending, 204);
		assertThat(billing.payment(userId, payment.paymentId()).status()).isEqualTo("PENDING");
		assertServiceCreditAccess(userId, "FREE", "DEFAULT_FREE", false);

		var failed = fixture(payment.paymentId(), 1006, base + 1, 810002);
		sign(failed);
		postIpn(failed, 204);
		assertThat(billing.payment(userId, payment.paymentId()).status()).isEqualTo("FAILED");
		assertServiceCreditAccess(userId, "FREE", "DEFAULT_FREE", false);
		assertThat(jdbc.sql("select count(*) from service_credit_period where source='PAID' and source_reference=:id")
				.param("id", payment.subscriptionId().toString()).query(Long.class).single()).isZero();

		var lateSuccess = fixture(payment.paymentId(), 0, base + 2, 810003);
		sign(lateSuccess);
		postIpn(lateSuccess, 204);
		assertThat(billing.payment(userId, payment.paymentId()).status()).isEqualTo("FAILED");
		assertServiceCreditAccess(userId, "FREE", "DEFAULT_FREE", false);
		assertThat(jdbc.sql("select count(*) from service_credit_period where source='PAID' and source_reference=:id")
				.param("id", payment.subscriptionId().toString()).query(Long.class).single()).isZero();
		assertThat(jdbc.sql("select failure_code from momo_payment_ipn where trans_id=810003")
				.query(String.class).single()).isEqualTo("PAYMENT_ALREADY_FINAL");
	}

	@Test
	void acknowledgesVerifiedMismatchesWithoutMutatingThePaymentAndRejectsMissingFields() throws Exception {
		var userId = UUID.randomUUID();
		var payment = billing.checkout(userId, PLUS, key("mismatch"));
		var base = Instant.now().toEpochMilli();
		var amount = fixture(payment.paymentId(), 0, base, 820001);
		amount.put("amount", amount.get("amount").longValue() + 1);
		sign(amount);
		postIpn(amount, 204);
		var request = fixture(payment.paymentId(), 0, base + 1, 820002);
		request.put("requestId", UUID.randomUUID().toString());
		sign(request);
		postIpn(request, 204);
		var order = fixture(payment.paymentId(), 0, base + 2, 820003);
		order.put("orderId", "unknown-order");
		sign(order);
		postIpn(order, 204);
		var partner = fixture(payment.paymentId(), 0, base + 3, 820004);
		partner.put("partnerCode", "OTHER_PARTNER");
		sign(partner);
		postIpn(partner, 204);

		assertThat(billing.payment(userId, payment.paymentId()).status()).isEqualTo("PENDING");
		assertThat(jdbc.sql("select failure_code from momo_payment_ipn where processing_status='VERIFIED_UNMATCHED'")
				.query(String.class).list()).contains("AMOUNT_MISMATCH", "REQUEST_MISMATCH", "ORDER_NOT_FOUND", "PARTNER_MISMATCH");

		var missing = fixture(payment.paymentId(), 0, base + 4, 820005);
		missing.remove("payType");
		postIpn(missing, 400);
	}

	@Test
	void expiredSuccessFailsSafelyAndPlusCanUpgradeOnlyToPremium() throws Exception {
		var expiredUser = UUID.randomUUID();
		var expired = billing.checkout(expiredUser, PLUS, key("expired"));
		expire(expired.paymentId());
		var expiredSuccess = fixture(expired.paymentId(), 0, Instant.now().toEpochMilli(), 830001);
		sign(expiredSuccess);
		postIpn(expiredSuccess, 204);
		assertThat(billing.payment(expiredUser, expired.paymentId()).status()).isEqualTo("FAILED");
		assertServiceCreditAccess(expiredUser, "FREE", "DEFAULT_FREE", false);

		var userId = UUID.randomUUID();
		var plus = billing.checkout(userId, PLUS, key("plus"));
		var plusSuccess = fixture(plus.paymentId(), 0, Instant.now().plusSeconds(1).toEpochMilli(), 830002);
		sign(plusSuccess);
		postIpn(plusSuccess, 204);
		var upgrade = billing.checkout(userId, PREMIUM, key("upgrade"));
		assertThat(upgrade.purpose()).isEqualTo("UPGRADE");
		assertThat(upgrade.amountVnd()).isEqualTo(10_000L);
		assertThat(billing.payment(userId, upgrade.paymentId()).status()).isEqualTo("PENDING");
		assertServiceCreditAccess(userId, "PLUS", "ACTIVE", true);
		assertThat(jdbc.sql("select offset_minor from subscription_upgrade where payment_id=:id")
				.param("id", upgrade.paymentId()).query(Long.class).single()).isZero();
		assertThat(jdbc.sql("select available_credit_value_minor from subscription_upgrade where payment_id=:id")
				.param("id", upgrade.paymentId()).query(Long.class).single()).isEqualTo(1_200_000L);
		assertThat(jdbc.sql("""
				select count(*) from service_credit c join service_credit_period p on p.id=c.period_id
				where p.account_id=:id and c.state='UPGRADE_HELD'
				""").param("id", userId).query(Long.class).single()).isEqualTo(4);
		var premiumSuccess = fixture(upgrade.paymentId(), 0, Instant.now().plusSeconds(2).toEpochMilli(), 830003);
		sign(premiumSuccess);
		postIpn(premiumSuccess, 204);
		assertServiceCreditAccess(userId, "PREMIUM", "ACTIVE", true);
		assertThat(jdbc.sql("select package_code from current_service_entitlement where account_id=:id")
				.param("id", userId).query(String.class).single()).isEqualTo("PREMIUM");
		assertThat(jdbc.sql("select count(*) from service_credit c join service_credit_period p on p.id=c.period_id where p.account_id=:id and c.state='AVAILABLE'")
				.param("id", userId).query(Long.class).single()).isEqualTo(10);
		assertThat(jdbc.sql("select count(*) from service_credit c join service_credit_period p on p.id=c.period_id where p.account_id=:id and c.state='REVOKED'")
				.param("id", userId).query(Long.class).single()).isEqualTo(4);
		assertThatThrownBy(() -> billing.checkout(userId, PLUS, key("downgrade")))
				.isInstanceOfSatisfying(ApiException.class,
						exception -> assertThat(exception.code()).isEqualTo("SUBSCRIPTION_DOWNGRADE_NOT_SUPPORTED"));
	}

	@Test
	void sameInstantSandboxUpgradeCreatesTenNewCreditsWithoutRewritingPlusSnapshots() throws Exception {
		var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
		org.mockito.Mockito.doReturn(now).when(clock).instant();
		var userId = UUID.randomUUID();
		var plus = billing.checkout(userId, PLUS, key("same-instant-plus"));
		var purchased = fixture(plus.paymentId(), 0, now.toEpochMilli(), Math.abs((long) UUID.randomUUID().hashCode()) + 1);
		sign(purchased);
		postIpn(purchased, 204);
		var upgrade = billing.checkout(userId, PREMIUM, key("same-instant-premium"));
		var upgraded = fixture(upgrade.paymentId(), 0, now.toEpochMilli(), Math.abs((long) UUID.randomUUID().hashCode()) + 1);
		sign(upgraded);
		postIpn(upgraded, 204);
		postIpn(upgraded, 204);
		assertThat(credits.current(userId).balance().available()).isEqualTo(10);
		assertThat(jdbc.sql("select count(*) from service_credit_period where account_id=:id")
				.param("id", userId).query(Long.class).single()).isEqualTo(2);
		assertThat(jdbc.sql("select package_code from service_credit_period where account_id=:id and plan_version=:version")
				.param("id", userId).param("version", PLUS.toString()).query(String.class).single()).isEqualTo("PLUS");
		for (var payment : new PaymentResponse[] {plus, upgrade}) {
			var periodStart = jdbc.sql("""
					select p.period_start from service_credit_period p
					join user_subscription s on s.user_id=p.account_id and s.id::text=p.source_reference
					join payment_transaction pt on pt.subscription_id=s.id and pt.target_plan_version_id::text=p.plan_version
					where pt.id=:paymentId and p.period_start=pt.paid_at
					""").param("paymentId", payment.paymentId()).query(java.sql.Timestamp.class).single().toInstant();
			assertThat(periodStart).isEqualTo(now);
		}
		var purchaseResult = mvc.perform(get("/api/v1/admin/commercial/provenance")
				.param("paymentId", plus.paymentId().toString())
				.with(role(UUID.randomUUID(), "ROLE_ADMIN")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.credits.length()").value(4))
				.andReturn();
		var upgradeResult = mvc.perform(get("/api/v1/admin/commercial/provenance")
				.param("paymentId", upgrade.paymentId().toString())
				.with(role(UUID.randomUUID(), "ROLE_ADMIN")))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.credits.length()").value(10))
				.andReturn();
		var purchaseIds = new java.util.HashSet<String>();
		json.readTree(purchaseResult.getResponse().getContentAsByteArray()).path("credits")
				.forEach(credit -> purchaseIds.add(credit.path("creditId").asText()));
		var upgradeIds = new java.util.HashSet<String>();
		json.readTree(upgradeResult.getResponse().getContentAsByteArray()).path("credits")
				.forEach(credit -> upgradeIds.add(credit.path("creditId").asText()));
		assertThat(purchaseIds).hasSize(4);
		assertThat(upgradeIds).hasSize(10).doesNotContainAnyElementsOf(purchaseIds);
	}

	@Test
	void expiresAbandonedPurchasesAndReleasesUpgradeCreditsWithoutAnIpn() throws Exception {
		var abandonedUser = UUID.randomUUID();
		var abandoned = billing.checkout(abandonedUser, PLUS, key("abandoned"));
		assertServiceCreditAccess(abandonedUser, "FREE", "DEFAULT_FREE", false);
		expire(abandoned.paymentId());
		billing.expirePendingCheckouts();
		assertThat(billing.payment(abandonedUser, abandoned.paymentId()).status()).isEqualTo("FAILED");
		assertServiceCreditAccess(abandonedUser, "FREE", "DEFAULT_FREE", false);
		assertThat(jdbc.sql("select status from user_subscription where id=:id")
				.param("id", abandoned.subscriptionId()).query(String.class).single()).isEqualTo("ENDED");

		var upgradingUser = UUID.randomUUID();
		var plus = billing.checkout(upgradingUser, PLUS, key("expiry-plus"));
		var success = fixture(plus.paymentId(), 0, Instant.now().toEpochMilli(), 840001);
		sign(success);
		postIpn(success, 204);
		var upgrade = billing.checkout(upgradingUser, PREMIUM, key("abandoned-upgrade"));
		var originalSnapshots = upgradeCreditSnapshots(upgrade.paymentId());
		assertThat(originalSnapshots).hasSize(4);
		assertServiceCreditAccess(upgradingUser, "PLUS", "ACTIVE", true);
		expire(upgrade.paymentId());
		billing.expirePendingCheckouts();

		assertThat(billing.payment(upgradingUser, upgrade.paymentId()).status()).isEqualTo("FAILED");
		assertServiceCreditAccess(upgradingUser, "PLUS", "ACTIVE", true);
		assertThat(jdbc.sql("select status from subscription_upgrade where payment_id=:id")
				.param("id", upgrade.paymentId()).query(String.class).single()).isEqualTo("EXPIRED");
		assertThat(jdbc.sql("""
				select count(*) from service_credit c join service_credit_period p on p.id=c.period_id
				where p.account_id=:id and c.state='AVAILABLE'
				""").param("id", upgradingUser).query(Long.class).single()).isEqualTo(4);

		var retry = billing.checkout(upgradingUser, PREMIUM, key("retry-abandoned-upgrade"));
		assertThat(retry.paymentId()).isNotEqualTo(upgrade.paymentId());
		assertThat(retry.status()).isEqualTo("PENDING");
		assertThat(upgradeCreditSnapshots(retry.paymentId())).isEqualTo(originalSnapshots);
		assertThat(upgradeCreditSnapshots(upgrade.paymentId())).isEqualTo(originalSnapshots);
		var retrySuccess = fixture(retry.paymentId(), 0, Instant.now().toEpochMilli(), 840002);
		sign(retrySuccess);
		postIpn(retrySuccess, 204);
		postIpn(retrySuccess, 204);
		assertThat(billing.payment(upgradingUser, retry.paymentId()).status()).isEqualTo("SUCCEEDED");
		assertThat(billing.payment(upgradingUser, upgrade.paymentId()).status()).isEqualTo("FAILED");
		assertServiceCreditAccess(upgradingUser, "PREMIUM", "ACTIVE", true);
		assertThat(credits.current(upgradingUser).balance().available()).isEqualTo(10);
		assertThat(jdbc.sql("""
				select count(*) from service_credit c join service_credit_period p on p.id=c.period_id
				where p.account_id=:id and c.state='REVOKED'
				""").param("id", upgradingUser).query(Long.class).single()).isEqualTo(4);
		assertThat(upgradeCreditSnapshots(upgrade.paymentId())).isEqualTo(originalSnapshots);
		assertThat(jdbc.sql("""
				select event_type || ':' || count(*) from service_credit_ledger
				where account_id=:id and event_type in ('UPGRADE_HELD', 'UPGRADE_RELEASED', 'UPGRADE_REVOKED', 'REVOKED')
				 and appointment_id is null
				group by event_type order by event_type
				""").param("id", upgradingUser).query(String.class).list())
				.containsExactly("UPGRADE_HELD:8", "UPGRADE_RELEASED:4", "UPGRADE_REVOKED:4");
	}

	@Test
	void concurrentFreshUpgradeCommandsStillCreateOnlyOnePendingUpgrade() throws Exception {
		var userId = UUID.randomUUID();
		var plus = billing.checkout(userId, PLUS, key("concurrent-upgrade-plus"));
		var success = fixture(plus.paymentId(), 0, Instant.now().toEpochMilli(), 840003);
		sign(success);
		postIpn(success, 204);
		var ready = new CountDownLatch(2);
		var start = new CountDownLatch(1);
		Callable<Object> checkout = () -> {
			ready.countDown();
			assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
			try {
				return billing.checkout(userId, PREMIUM, key("concurrent-upgrade"));
			}
			catch (ApiException exception) {
				return exception.code();
			}
		};
		try (var executor = Executors.newFixedThreadPool(2)) {
			var first = executor.submit(checkout);
			var second = executor.submit(checkout);
			try {
				assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
			}
			finally {
				start.countDown();
			}
			var outcomes = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
			assertThat(outcomes).filteredOn(PaymentResponse.class::isInstance).hasSize(1);
			assertThat(outcomes).contains("SUBSCRIPTION_UPGRADE_PENDING");
		}
		assertThat(jdbc.sql("""
				select count(*) from subscription_upgrade u join user_subscription s on s.id=u.subscription_id
				where s.user_id=:id and u.status='PENDING_PAYMENT'
				""").param("id", userId).query(Long.class).single()).isOne();
		assertThat(jdbc.sql("""
				select count(*) from subscription_upgrade_credit uc
				join subscription_upgrade u on u.id=uc.upgrade_id
				join user_subscription s on s.id=u.subscription_id where s.user_id=:id
				""").param("id", userId).query(Long.class).single()).isEqualTo(4);
		assertThat(jdbc.sql("""
				select count(*) from service_credit c join service_credit_period p on p.id=c.period_id
				where p.account_id=:id and c.state='UPGRADE_HELD'
				""").param("id", userId).query(Long.class).single()).isEqualTo(4);
	}

	private List<java.util.Map<String, Object>> upgradeCreditSnapshots(UUID paymentId) {
		return jdbc.sql("""
				select uc.credit_id, uc.allocated_value_minor from subscription_upgrade_credit uc
				join subscription_upgrade u on u.id=uc.upgrade_id
				where u.payment_id=:id order by uc.credit_id
				""").param("id", paymentId).query().listOfRows();
	}

	private void assertServiceCreditAccess(UUID userId, String packageCode, String entitlementState,
			boolean supportPlanEnabled) throws Exception {
		mvc.perform(get("/api/v1/service-credits").with(user(userId)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.packageCode").value(packageCode))
				.andExpect(jsonPath("$.entitlementState").value(entitlementState))
				.andExpect(jsonPath("$.supportPlanEnabled").value(supportPlanEnabled));
	}

	private ObjectNode fixture(UUID paymentId, int resultCode, long responseTime, long transId) {
		var values = jdbc.sql("select momo_order_id, momo_request_id, amount_minor from payment_transaction where id=:id")
				.param("id", paymentId).query((row, ignored) -> new String[] { row.getString(1), row.getString(2), row.getString(3) }).single();
		var node = json.createObjectNode();
		node.put("partnerCode", PARTNER);
		node.put("orderId", values[0]);
		node.put("requestId", values[1]);
		node.put("amount", Long.parseLong(values[2]));
		node.put("orderInfo", "MentalBridge plan checkout");
		node.put("orderType", "momo_wallet");
		node.put("transId", transId);
		node.put("resultCode", resultCode);
		node.put("message", resultCode == 0 ? "Successful." : "Provider result");
		node.put("payType", "qr");
		node.put("responseTime", responseTime);
		node.put("extraData", "");
		node.put("signature", "0".repeat(64));
		return node;
	}

	private void sign(ObjectNode node) throws Exception {
		var raw = "accessKey=" + ACCESS_KEY + "&amount=" + node.get("amount").longValue()
				+ "&extraData=" + node.get("extraData").textValue() + "&message=" + node.get("message").textValue()
				+ "&orderId=" + node.get("orderId").textValue() + "&orderInfo=" + node.get("orderInfo").textValue()
				+ "&orderType=" + node.get("orderType").textValue() + "&partnerCode=" + node.get("partnerCode").textValue()
				+ "&payType=" + node.get("payType").textValue() + "&requestId=" + node.get("requestId").textValue()
				+ "&responseTime=" + node.get("responseTime").longValue() + "&resultCode=" + node.get("resultCode").intValue()
				+ "&transId=" + node.get("transId").longValue();
		var mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(SECRET_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
		node.put("signature", HexFormat.of().formatHex(mac.doFinal(raw.getBytes(StandardCharsets.UTF_8))));
	}

	private void postIpn(ObjectNode payload, int expectedStatus) throws Exception {
		mvc.perform(post("/internal/v1/payments/momo/ipn").contentType("application/json")
				.content(json.writeValueAsBytes(payload))).andExpect(status().is(expectedStatus));
	}

	private long receiptCount(UUID paymentId) {
		return jdbc.sql("select count(*) from momo_payment_ipn where payment_id=:id")
				.param("id", paymentId).query(Long.class).single();
	}

	private void expire(UUID paymentId) {
		var now = clock.instant();
		jdbc.sql("""
				update payment_transaction set created_at=:createdAt,
				 expires_at=:expiresAt where id=:id
				""")
				.param("createdAt", java.sql.Timestamp.from(now.minusSeconds(1200)))
				.param("expiresAt", java.sql.Timestamp.from(now.minusSeconds(1)))
				.param("id", paymentId).update();
	}

	private String key(String prefix) { return prefix + "-" + UUID.randomUUID(); }
	private org.springframework.test.web.servlet.request.RequestPostProcessor user(UUID id) { return role(id, "ROLE_USER"); }
	private org.springframework.test.web.servlet.request.RequestPostProcessor role(UUID id, String authority) {
		return jwt().jwt(token -> token.subject(id.toString())).authorities(new SimpleGrantedAuthority(authority));
	}
}
