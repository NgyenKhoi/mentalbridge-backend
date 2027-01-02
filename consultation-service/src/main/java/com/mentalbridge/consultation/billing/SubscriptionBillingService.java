package com.mentalbridge.consultation.billing;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.mentalbridge.consultation.billing.SubscriptionBillingRepository.CurrentSubscription;
import com.mentalbridge.consultation.billing.SubscriptionBillingRepository.Plan;
import com.mentalbridge.consultation.credits.ServiceCreditLedger;
import com.mentalbridge.consultation.shared.ApiException;

@Service
public class SubscriptionBillingService {

	private static final Logger LOGGER = LoggerFactory.getLogger(SubscriptionBillingService.class);
	private static final int HISTORY_LIMIT = 50;
	private static final String SANDBOX_POLICY = "sandbox-full-price-v1";
	private final SubscriptionBillingRepository repository;
	private final Clock clock;
	private final BillingProperties properties;
	private final CollectPaymentGateway gateway;
	private final PayosPaymentWebhookService payos;
	private final PaymentSettlementService settlement;
	private final TransactionTemplate transactions;
	private final ServiceCreditLedger credits;

	SubscriptionBillingService(SubscriptionBillingRepository repository, Clock clock, BillingProperties properties,
			CollectPaymentGateway gateway, PayosPaymentWebhookService payos, PaymentSettlementService settlement,
			PlatformTransactionManager transactionManager, ServiceCreditLedger credits) {
		this.repository = repository;
		this.clock = clock;
		this.properties = properties;
		this.gateway = gateway;
		this.payos = payos;
		this.settlement = settlement;
		this.transactions = new TransactionTemplate(transactionManager);
		this.credits = credits;
	}

	@Transactional(readOnly = true)
	public PlanCatalogueResponse catalogue() {
		var now = databaseNow();
		var plans = repository.catalogue(now, this::upgrades);
		var checkoutEnabled = properties.checkoutEnabled() && plans.stream().allMatch(plan ->
				!SANDBOX_POLICY.equals(plan.pricingPolicyVersion()) || properties.sandboxCheckoutAllowed());
		return new PlanCatalogueResponse(plans, checkoutEnabled, gateway.provider(), clock.instant());
	}

	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public PaymentResponse checkout(UUID userId, UUID targetVersionId, String idempotencyKey) {
		validateKey(idempotencyKey);
		if (!properties.checkoutEnabled()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
				"PAYMENT_CHECKOUT_DISABLED", "Payment checkout is not enabled");
		var prepared = transactions.execute(ignored -> prepareCheckout(userId, targetVersionId, idempotencyKey));
		if (!prepared.created()) return prepared.payment();
		var payment = prepared.payment();
		var request = repository.preparedIdentity(payment.paymentId());
        var checkout = gateway.create(request.orderId(), request.requestId(), request.orderCode(), payment.amountVnd(), payment.expiresAt());
		return transactions.execute(ignored -> {
			repository.recordCheckout(payment.paymentId(), checkout.checkoutUrl(), checkout.qrCodeUrl(),
					checkout.paymentLinkId(), checkout.qrCode(), checkout.bin(), checkout.accountNumber(),
					checkout.accountName(), checkout.description(), databaseNow());
			return findPaymentById(payment.paymentId());
		});
	}

	private CheckoutPreparation prepareCheckout(UUID userId, UUID targetVersionId, String idempotencyKey) {
		repository.lockCheckout(userId);
		var replay = findByUserAndKey(userId, idempotencyKey);
		if (replay != null) {
			if (!replay.planVersionId().equals(targetVersionId)) throw conflict("IDEMPOTENCY_KEY_REUSED",
					"Idempotency key was reused for another plan");
			return new CheckoutPreparation(replay, false);
		}
		var target = activePlan(targetVersionId);
		if (SANDBOX_POLICY.equals(target.pricingPolicyVersion()) && !properties.sandboxCheckoutAllowed()) {
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_CHECKOUT_DISABLED",
					"Sandbox plans cannot use a production checkout provider");
		}
		if ("FREE".equals(target.planCode())) throw conflict("FREE_PLAN_CHECKOUT_NOT_REQUIRED",
				"The free plan does not require checkout");
		var now = databaseNow();
		endExpiredSubscriptions(userId, now);
		if (repository.countPendingPurchases(userId) > 0) {
			throw conflict("SUBSCRIPTION_PAYMENT_PENDING", "A purchase checkout is already pending");
		}
		var current = repository.lockCurrentSubscription(userId, now);
		if (current == null) {
			var projected = repository.projectedEntitlement(userId, databaseNow());
			if (projected.isPresent()) throw conflict("SUBSCRIPTION_NOT_MANAGED",
					"The current paid or demo entitlement is not managed by this checkout flow");
			return new CheckoutPreparation(purchase(userId, target, idempotencyKey), true);
		}
		if ("PLUS".equals(current.planCode()) && "PREMIUM".equals(target.planCode())) {
			return new CheckoutPreparation(upgrade(current, target, idempotencyKey), true);
		}
		if ("PREMIUM".equals(current.planCode()) && "PLUS".equals(target.planCode())) {
			throw conflict("SUBSCRIPTION_DOWNGRADE_NOT_SUPPORTED", "Subscription downgrade is not supported");
		}
		throw conflict("SUBSCRIPTION_PLAN_CHANGE_NOT_ALLOWED", "The requested plan change is not allowed");
	}

	@Scheduled(fixedDelayString = "${mentalbridge.consultation.billing.expiry-interval:PT1M}")
	public void endDueSubscriptions() {
		var owners = repository.ownersWithDueSubscriptions(databaseNow());
		for (var owner : owners) {
			try {
				transactions.executeWithoutResult(ignored -> {
					repository.lockCheckout(owner);
					endExpiredSubscriptions(owner, databaseNow());
				});
			}
			catch (RuntimeException exception) {
				LOGGER.error("Subscription expiry failed for userId={} error={}", owner, exception.getClass().getSimpleName());
			}
		}
	}

	private void endExpiredSubscriptions(UUID userId, OffsetDateTime now) {
		if (repository.hasDueSubscriptionWithPendingUpgrade(userId, now)) {
			throw conflict("SUBSCRIPTION_UPGRADE_PENDING", "An upgrade checkout is already pending");
		}
		var ended = repository.endDueSubscriptions(userId, now);
		for (var subscriptionId : ended) {
			repository.recordPeriodEnded(subscriptionId, now);
		}
	}

	@Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PaymentResponse payment(UUID userId, UUID paymentId) {
        var payment = findPayment(userId, paymentId);
        if ("PAYOS".equals(payment.provider()) && ("PENDING".equals(payment.status())
                || ("FAILED".equals(payment.status()) && "EXPIRED".equals(payment.terminalReason())))) payos.reconcile(paymentId);
        return findPayment(userId, paymentId);
    }

	/** The buyer abandons a pending checkout: the provider link is closed first, so a late transfer cannot settle it. */
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public PaymentResponse cancelPending(UUID userId, UUID paymentId) {
		var payment = findPayment(userId, paymentId);
		if (!"PENDING".equals(payment.status())) return payment;
		if ("PAYOS".equals(payment.provider())) payos.cancelByBuyer(paymentId);
		else transactions.executeWithoutResult(ignored ->
				settlement.fail(settlement.lock(paymentId), clock.instant(), "CANCELLED"));
		return findPayment(userId, paymentId);
	}

	@Transactional(readOnly = true)
	public PaymentResponse.History history(UUID userId) {
		var items = repository.recentPaymentIds(userId, HISTORY_LIMIT).stream()
				.map(id -> findPayment(userId, id)).toList();
		return new PaymentResponse.History(items, items.size(), clock.instant());
	}

    @Scheduled(fixedDelayString = "${mentalbridge.consultation.billing.expiry-interval:PT1M}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void expirePendingCheckouts() {
        var now = clock.instant();
        var paymentIds = repository.duePendingCheckouts(databaseInstant(now),
                databaseInstant(now.minus(PayosPaymentWebhookService.PENDING_REVIEW_LIMIT)));
        for (var paymentId : paymentIds) {
            var provider = repository.paymentProvider(paymentId);
            if ("PAYOS".equals(provider)) payos.reconcile(paymentId);
            else transactions.executeWithoutResult(ignored -> {
                var payment = settlement.lock(paymentId);
                if (payment != null && !payment.expiresAt().isAfter(now)) settlement.fail(payment, now, "EXPIRED");
            });
        }
    }

	private PaymentResponse purchase(UUID userId, Plan target, String idempotencyKey) {
		var now = clock.instant();
		var subscriptionId = UUID.randomUUID();
		repository.insertPendingPurchase(subscriptionId, userId, target.id(), idempotencyKey, databaseInstant(now));
		return createPayment(subscriptionId, target, "PURCHASE", idempotencyKey, target.priceMinor(), now);
	}

	private PaymentResponse upgrade(CurrentSubscription current, Plan target, String idempotencyKey) {
		if (!current.pricingPolicyVersion().equals(target.pricingPolicyVersion())) {
			throw conflict("SUBSCRIPTION_PRICING_POLICY_MISMATCH", "Historical and sandbox pricing cannot be combined");
		}
		var now = clock.instant();
		if (!current.periodEnd().isAfter(now)) throw conflict("SUBSCRIPTION_PERIOD_EXPIRED",
				"The current subscription period has ended");
		var existing = repository.pendingUpgradePayment(current.id());
		if (existing.isPresent()) throw conflict("SUBSCRIPTION_UPGRADE_PENDING", "An upgrade checkout is already pending");
		var totalSeconds = ChronoUnit.SECONDS.between(current.periodStart(), current.periodEnd());
		var remainingSeconds = ChronoUnit.SECONDS.between(now, current.periodEnd());
		var availableValue = repository.availableCreditValue(current.userId(), current.id());
		var remainingFeature = Math.floorDiv(Math.multiplyExact(current.nonConsultationValueMinor(), remainingSeconds),
				totalSeconds);
		var offset = SANDBOX_POLICY.equals(target.pricingPolicyVersion()) ? 0L
				: Math.addExact(remainingFeature, availableValue);
		var due = target.priceMinor() - offset;
		if (due <= 0) throw conflict("SUBSCRIPTION_UPGRADE_AMOUNT_INVALID", "Upgrade amount must be positive");
		var payment = createPayment(current.id(), target, "UPGRADE", idempotencyKey, due, now);
		var upgradeId = UUID.randomUUID();
		repository.insertUpgrade(upgradeId, current.id(), current.planVersionId(), target.id(), payment.paymentId(),
				databaseInstant(current.periodStart()), databaseInstant(current.periodEnd()), totalSeconds,
				remainingSeconds, remainingFeature, availableValue, offset, due, idempotencyKey, databaseInstant(now),
				databaseInstant(payment.expiresAt()), target.pricingPolicyVersion());
		repository.attachAvailableCredits(upgradeId, current.userId(), current.id());
		credits.holdForUpgrade(upgradeId, now);
		return payment;
	}

	private PaymentResponse createPayment(UUID subscriptionId, Plan target, String purpose, String idempotencyKey,
			long amount, Instant now) {
		var paymentId = UUID.randomUUID();
		var orderId = "MB" + paymentId.toString().replace("-", "");
		var requestId = UUID.randomUUID().toString();
		var expiresAt = now.plus(properties.getCheckoutTtl()).truncatedTo(ChronoUnit.SECONDS);
        var provider = gateway.provider();
        var numericOrder = "MOMO".equals(provider) ? null
                : repository.nextOrderCode();
		repository.insertPayment(paymentId, subscriptionId, target.id(), provider,
				"PAYOS".equals(provider) ? null : orderId, "PAYOS".equals(provider) ? null : requestId, numericOrder,
				amount, purpose, idempotencyKey, databaseInstant(expiresAt), databaseInstant(now));
		return findPaymentById(paymentId);
	}


	private PaymentResponse findByUserAndKey(UUID userId, String key) {
		return repository.paymentIdByUserAndKey(userId, key).map(this::findPaymentById).orElse(null);
	}

	private PaymentResponse findPayment(UUID userId, UUID paymentId) {
		var owned = repository.ownedPaymentId(userId, paymentId);
		if (owned.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "Payment was not found");
		return findPaymentById(paymentId);
	}

	private PaymentResponse findPaymentById(UUID paymentId) {
		return repository.payment(paymentId);
	}

	private Plan activePlan(UUID id) {
		return repository.activePlan(id, databaseNow())
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "PLAN_VERSION_NOT_AVAILABLE",
						"Plan version is not available"));
	}

	private List<String> upgrades(String planCode) {
		return switch (planCode) {
			case "FREE" -> List.of("PLUS", "PREMIUM");
			case "PLUS" -> List.of("PREMIUM");
			default -> List.of();
		};
	}

	private void validateKey(String key) {
		if (key == null || key.length() < 16 || key.length() > 128 || !key.chars().allMatch(c -> c >= 33 && c <= 126)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_INVALID",
					"Idempotency-Key must contain 16 to 128 visible ASCII characters");
		}
	}

	private OffsetDateTime databaseNow() { return databaseInstant(clock.instant()); }
	private OffsetDateTime databaseInstant(Instant value) { return OffsetDateTime.ofInstant(value, ZoneOffset.UTC); }
	private ApiException conflict(String code, String message) { return new ApiException(HttpStatus.CONFLICT, code, message); }

	private record CheckoutPreparation(PaymentResponse payment, boolean created) { }
}
