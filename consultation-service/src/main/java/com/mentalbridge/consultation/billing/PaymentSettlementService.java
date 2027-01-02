package com.mentalbridge.consultation.billing;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.mentalbridge.consultation.credits.ServiceCreditLedger;
import com.mentalbridge.consultation.credits.ServiceCreditService;

@Service
class PaymentSettlementService {

    private final PaymentSettlementRepository repository;
    private final ServiceCreditService credits;
    private final CommercialAccountLock accountLock;
    private final ServiceCreditLedger creditLedger;

    PaymentSettlementService(PaymentSettlementRepository repository, ServiceCreditService credits,
            CommercialAccountLock accountLock, ServiceCreditLedger creditLedger) {
        this.repository = repository;
        this.credits = credits;
        this.accountLock = accountLock;
        this.creditLedger = creditLedger;
    }

    Payment lock(UUID paymentId) {
        if (!lockOwner(repository.ownerOfPayment(paymentId))) return null;
        return repository.lockPayment(paymentId);
    }

    Payment lockPayos(long orderCode) {
        if (!lockOwner(repository.ownerOfPayosOrder(orderCode))) return null;
        return repository.lockPayosPayment(orderCode);
    }

    Payment lockMomo(String orderId) {
        if (!lockOwner(repository.ownerOfMomoOrder(orderId))) return null;
        return repository.lockMomoPayment(orderId);
    }

    private boolean lockOwner(Optional<UUID> owner) {
        if (owner.isEmpty()) return false;
        accountLock.lock(owner.orElseThrow());
        return true;
    }

    boolean succeed(Payment payment, Instant now) {
        if (payment == null || !"PENDING".equals(payment.status())
                || (!"PAYOS".equals(payment.provider()) && !payment.expiresAt().isAfter(now))) return false;
		var expectedSubscriptionStatus = "PURCHASE".equals(payment.purpose()) ? "PENDING_PAYMENT" : "ACTIVE";
		if (!expectedSubscriptionStatus.equals(payment.subscriptionStatus())) return false;
        var changed = repository.markPaymentSucceeded(payment.id(), databaseInstant(now));
        if (changed == 0) return false;
		if ("UPGRADE".equals(payment.purpose())) {
			creditLedger.revokeUpgradeHeld(payment.id(), now);
			repository.applyPendingUpgrade(payment.id(), databaseInstant(now));
		}
		var plan = repository.plan(payment.targetPlanVersionId());
		var periodEnd = OffsetDateTime.ofInstant(now, ZoneOffset.UTC).plusMonths(plan.billingMonths()).toInstant();
		var subscriptionChanged = repository.activateSubscription(payment.subscriptionId(), plan.id(),
				databaseInstant(now), databaseInstant(periodEnd), expectedSubscriptionStatus);
		if (subscriptionChanged != 1) throw new IllegalStateException("Subscription changed during payment settlement");
		repository.recordActivation(payment.subscriptionId(),
				"PURCHASE".equals(payment.purpose()) ? "PENDING_PAYMENT" : "ACTIVE",
				"PURCHASE".equals(payment.purpose()) ? "PURCHASE_PAYMENT_CONFIRMED" : "UPGRADE_PAYMENT_CONFIRMED",
				databaseInstant(now));
		repository.grantPaidEntitlement(payment.userId(), plan.planCode(), payment.subscriptionId(),
				databaseInstant(now), databaseInstant(periodEnd));
		credits.current(payment.userId());
        return true;
    }

    boolean fail(Payment payment, Instant now, String terminalReason) {
        if (payment == null || !"PENDING".equals(payment.status())) return false;
        var changed = repository.markPaymentFailed(payment.id(), terminalReason, databaseInstant(now));
        if (changed == 0) return false;
        var reason = switch (terminalReason) {
            case "EXPIRED" -> "PAYMENT_EXPIRED";
            case "CANCELLED" -> "PAYMENT_CANCELLED";
            default -> "PROVIDER_PAYMENT_FAILED";
        };
		if ("UPGRADE".equals(payment.purpose())) {
			creditLedger.releaseUpgradeHeld(payment.id(), now);
			repository.closePendingUpgrade(payment.id(), "EXPIRED".equals(terminalReason) ? "EXPIRED" : "FAILED",
					databaseInstant(now));
		}
		else {
			repository.endPendingSubscription(payment.subscriptionId(), reason, databaseInstant(now));
		}
        return true;
    }

    private OffsetDateTime databaseInstant(Instant value) { return OffsetDateTime.ofInstant(value, ZoneOffset.UTC); }
    record Payment(UUID id, UUID subscriptionId, UUID targetPlanVersionId, String requestId, long amount,
            String status, String purpose, Instant expiresAt, Long responseTime, UUID userId,
            String provider, Long orderCode, String paymentLinkId, String subscriptionStatus) { }
}
