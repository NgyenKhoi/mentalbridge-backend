package com.mentalbridge.consultation.billing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.mentalbridge.consultation.shared.ApiException;

@Service
class PayosPaymentWebhookService {

    private static final String CONTRACT_VERSION = "payos-collect-v1";
    private static final int CANCEL_ATTEMPT_LIMIT = 6;
    static final Duration PENDING_REVIEW_LIMIT = Duration.ofHours(24);
    private static final String REVIEW_DEADLINE = "PAYOS_REVIEW_DEADLINE";
    private final PayosPaymentRepository repository;
    private final Clock clock;
    private final PayosCheckoutGateway gateway;
    private final PaymentSettlementService settlement;
    private final TransactionTemplate transactions;

    PayosPaymentWebhookService(PayosPaymentRepository repository, Clock clock, PayosCheckoutGateway gateway,
            PaymentSettlementService settlement, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.clock = clock;
        this.gateway = gateway;
        this.settlement = settlement;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void receive(String originalBody) {
        var verified = gateway.verify(originalBody);
        var evidence = new Evidence(verified.orderCode(), verified.amount(), verified.paymentLinkId(),
                verified.reference(), verified.successful());
        transactions.executeWithoutResult(ignored -> process(evidence, "WEBHOOK", sha256(originalBody), null));
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void reconcile(UUID paymentId) {
        var now = clock.instant();
        if (closeAfterReviewHorizon(paymentId, now)) {
            retryCancellation(paymentId);
            return;
        }
        var claimed = repository.claimStatusPoll(paymentId, databaseInstant(now.plusSeconds(30)), databaseInstant(now),
                databaseInstant(now.minus(PENDING_REVIEW_LIMIT)));
        if (claimed == null) {
            retryCancellation(paymentId);
            return;
        }
        boolean paidStatus;
        try {
            var status = gateway.query(claimed);
            paidStatus = "PAID".equals(status.status());
            transactions.executeWithoutResult(ignored -> applyStatus(paymentId, status));
            repository.clearStatusPollFailure(paymentId);
        }
        catch (ApiException exception) {
            repository.recordStatusPollFailure(paymentId, databaseInstant(clock.instant()));
            closeAfterReviewHorizon(paymentId, clock.instant());
            return;
        }
        if (paidStatus) {
            closeAfterReviewHorizon(paymentId, clock.instant());
            return;
        }
        expire(paymentId);
        retryCancellation(paymentId);
    }

    private boolean closeAfterReviewHorizon(UUID paymentId, Instant now) {
        var overdue = repository.isPendingPastReviewCutoff(paymentId, databaseInstant(now.minus(PENDING_REVIEW_LIMIT)));
        if (overdue) expire(paymentId);
        return overdue;
    }

    private void applyStatus(UUID paymentId, PayosCheckoutGateway.Status status) {
        if ("PAID".equals(status.status()) || "UNDERPAID".equals(status.status())) {
            var validTransaction = status.transactions() != null && status.transactions().size() == 1;
            var transaction = validTransaction ? status.transactions().getFirst() : null;
            var exact = "PAID".equals(status.status()) && validTransaction && transaction.amount() == status.amount()
                    && status.amountPaid() == status.amount() && status.amountRemaining() == 0;
            var evidence = new Evidence(status.orderCode(), status.amount(), status.paymentLinkId(),
                    transaction == null ? "" : transaction.reference(), exact);
            process(evidence, "RECONCILIATION", sha256(status.toString()), paymentId);
            return;
        }
        if ("CANCELLED".equals(status.status()) || "EXPIRED".equals(status.status()) || "FAILED".equals(status.status())) {
            applyTerminalStatus(paymentId, status);
        }
    }

    private void applyTerminalStatus(UUID paymentId, PayosCheckoutGateway.Status status) {
        var now = clock.instant();
        var reference = status.transactions() == null || status.transactions().isEmpty() ? "" : status.transactions().getFirst().reference();
        var evidence = new Evidence(status.orderCode(), status.amount(), status.paymentLinkId(), reference, false);
        var receiptId = insertReceipt(evidence, "RECONCILIATION", sha256(status.toString()), now);
        if (receiptId == null) return;
        lockLink(status.paymentLinkId());
        var payment = settlement.lock(paymentId);
        now = clock.instant();
        var failure = identityMismatch(payment, status.orderCode(), status.paymentLinkId(), status.amount());
        if (failure == null && !"PENDING".equals(payment.status())) failure = "PAYMENT_ALREADY_FINAL";
        if (payment != null) correlate(receiptId, payment.id());
        if (failure != null) {
            finish(receiptId, "VERIFIED_UNMATCHED", failure, now);
            return;
        }
        bindLink(payment, status.paymentLinkId());
        var reason = switch (status.status()) {
            case "EXPIRED" -> "EXPIRED";
            case "CANCELLED" -> "CANCELLED";
            default -> "PROVIDER_FAILED";
        };
        settlement.fail(payment, now, reason);
        finish(receiptId, "PROCESSED", reason, now);
    }

    private void process(Evidence evidence, String source, String payloadHash, UUID expectedPaymentId) {
        var now = clock.instant();
        var receiptId = insertReceipt(evidence, source, payloadHash, now);
        if (receiptId == null) return;
        repository.lockKey("payos-reference:" + evidence.reference());
        lockLink(evidence.paymentLinkId());
        var payment = expectedPaymentId == null ? settlement.lockPayos(evidence.orderCode()) : settlement.lock(expectedPaymentId);
        now = clock.instant();
        var mismatch = mismatch(payment, evidence, now);
        if (payment != null && "PAYOS".equals(payment.provider()) && "PENDING".equals(payment.status())
                && !payment.expiresAt().plus(PENDING_REVIEW_LIMIT).isAfter(now)) {
            settlement.fail(payment, now, "EXPIRED");
            repository.markReconciliation(payment.id(), REVIEW_DEADLINE, databaseInstant(now));
            correlate(receiptId, payment.id());
            finish(receiptId, "VERIFIED_UNMATCHED", mismatch == null ? "PAYMENT_ALREADY_FINAL" : mismatch, now);
            return;
        }
        if (payment != null) correlate(receiptId, payment.id());
        if (mismatch != null) {
            finish(receiptId, "VERIFIED_UNMATCHED", mismatch, now);
            return;
        }
        bindLink(payment, evidence.paymentLinkId());
        repository.recordReference(payment.id(), evidence.reference());
        settlement.succeed(payment, now);
        finish(receiptId, "PROCESSED", null, now);
    }

    private UUID insertReceipt(Evidence evidence, String source, String payloadHash, Instant now) {
        var receiptId = UUID.randomUUID();
        var dedup = sha256(CONTRACT_VERSION + "|" + source + "|" + payloadHash);
        var inserted = repository.insertReceipt(receiptId, CONTRACT_VERSION, source, dedup, evidence.orderCode(),
                evidence.amount(), evidence.paymentLinkId(), evidence.reference(), payloadHash, databaseInstant(now),
                evidence.successful() ? "00" : null, evidence.successful());
        return inserted ? receiptId : null;
    }

    private void lockLink(String link) {
        repository.lockKey("payos-link:" + link);
    }

    private void correlate(UUID receiptId, UUID paymentId) {
        repository.correlateReceipt(receiptId, paymentId);
    }

    private String mismatch(PaymentSettlementService.Payment payment, Evidence evidence, Instant now) {
        if (!evidence.successful()) return "PROVIDER_RESULT_NOT_SUCCESSFUL";
        var identityFailure = identityMismatch(payment, evidence.orderCode(), evidence.paymentLinkId(), evidence.amount());
        if (identityFailure != null) return identityFailure;
        if (evidence.reference() == null || evidence.reference().isBlank()) return "REFERENCE_INVALID";
        if (!"PENDING".equals(payment.status())) return "PAYMENT_ALREADY_FINAL";
        if (repository.countOtherPaymentsWithReference(evidence.reference(), payment.id()) > 0) return "REFERENCE_CONFLICT";
        if ("UPGRADE".equals(payment.purpose())
                && !repository.lockSubscriptionCurrent(payment.subscriptionId(), databaseInstant(now))) return "SUBSCRIPTION_NOT_CURRENT";
        return null;
    }

    private String identityMismatch(PaymentSettlementService.Payment payment, long orderCode, String link, long amount) {
        if (payment == null) return "ORDER_NOT_FOUND";
        if (!"PAYOS".equals(payment.provider()) || payment.orderCode() == null || payment.orderCode() != orderCode) return "ORDER_MISMATCH";
        if (payment.amount() != amount) return "AMOUNT_MISMATCH";
        if (payment.paymentLinkId() != null && !payment.paymentLinkId().equals(link)) return "LINK_MISMATCH";
        if (link == null || link.isBlank()) return "LINK_INVALID";
        if (repository.countOtherPaymentsWithLink(link, payment.id()) > 0) return "LINK_CONFLICT";
        return null;
    }

    private void bindLink(PaymentSettlementService.Payment payment, String link) {
        repository.bindLink(payment.id(), link);
    }

    private void finish(UUID receiptId, String status, String failure, Instant now) {
        repository.finishReceipt(receiptId, status, failure, databaseInstant(now));
    }

    private void expire(UUID paymentId) {
        var orderCode = transactions.execute(ignored -> {
            var payment = settlement.lock(paymentId);
            if (payment == null || !"PAYOS".equals(payment.provider()) || payment.expiresAt().isAfter(clock.instant())) return null;
            var now = clock.instant();
            if (!settlement.fail(payment, now, "EXPIRED")) return null;
            var reviewDeadlinePassed = !payment.expiresAt().plus(PENDING_REVIEW_LIMIT).isAfter(now);
            repository.scheduleCancellation(paymentId, reviewDeadlinePassed ? REVIEW_DEADLINE : "PAYOS_CANCEL_PENDING",
                    databaseInstant(now.plusSeconds(30)));
            return payment.orderCode();
        });
        if (orderCode != null) cancelExpired(paymentId, orderCode);
    }

    void cancelByBuyer(UUID paymentId) {
        var orderCode = repository.pendingOrderCode(paymentId);
        if (orderCode == null) return;
        try {
            gateway.cancel(orderCode);
        }
        catch (ApiException exception) {
            // PayOS refuses to cancel a link that was already paid or is unreachable: settle from the real status instead.
            reconcile(paymentId);
            throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_CANCEL_UNAVAILABLE", "Payment could not be cancelled");
        }
        transactions.executeWithoutResult(ignored -> settlement.fail(settlement.lock(paymentId), clock.instant(), "CANCELLED"));
    }

    void closeCancelledUpgradeLinks(UUID subscriptionId) {
        repository.cancelledUpgradesAwaitingLinkClose(subscriptionId).forEach(this::retryCancellation);
    }

    private void retryCancellation(UUID paymentId) {
        var now = clock.instant();
        var orderCode = repository.claimCancellationRetry(paymentId, databaseInstant(now.plusSeconds(30)),
                databaseInstant(now), CANCEL_ATTEMPT_LIMIT);
        if (orderCode != null) cancelExpired(paymentId, orderCode);
    }

    private void cancelExpired(UUID paymentId, long orderCode) {
        try {
            gateway.cancel(orderCode);
            repository.recordCancellationClosed(paymentId, REVIEW_DEADLINE);
        }
        catch (ApiException exception) {
            repository.recordCancellationFailure(paymentId, CANCEL_ATTEMPT_LIMIT, REVIEW_DEADLINE,
                    databaseInstant(clock.instant()));
        }
    }

    private String sha256(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception exception) { throw new IllegalStateException("Unable to hash payment evidence", exception); }
    }

    private OffsetDateTime databaseInstant(Instant value) { return OffsetDateTime.ofInstant(value, ZoneOffset.UTC); }
    private record Evidence(long orderCode, long amount, String paymentLinkId, String reference, boolean successful) { }
}
