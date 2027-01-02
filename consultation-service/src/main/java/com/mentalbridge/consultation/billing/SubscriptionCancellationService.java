package com.mentalbridge.consultation.billing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.mentalbridge.consultation.appointment.AppointmentTransitions;
import com.mentalbridge.consultation.billing.SubscriptionCancellationRepository.Subscription;
import com.mentalbridge.consultation.credits.ServiceCreditLedger;
import com.mentalbridge.consultation.shared.ApiException;

@Service
public class SubscriptionCancellationService {

	private static final String REASON = "OWNER_SUBSCRIPTION_CANCELLED";
	private static final UUID SYSTEM_ACTOR_ID = new UUID(0, 0);
	private final SubscriptionCancellationRepository repository;
	private final Clock clock;
	private final AppointmentTransitions transitions;
	private final ServiceCreditLedger creditLedger;
	private final CommercialAccountLock accountLock;
	private final PayosPaymentWebhookService payos;
	private final TransactionTemplate transactions;

	SubscriptionCancellationService(SubscriptionCancellationRepository repository, Clock clock,
			AppointmentTransitions transitions, ServiceCreditLedger creditLedger, CommercialAccountLock accountLock,
			PayosPaymentWebhookService payos, PlatformTransactionManager transactionManager) {
		this.repository = repository;
		this.clock = clock;
		this.transitions = transitions;
		this.creditLedger = creditLedger;
		this.accountLock = accountLock;
		this.payos = payos;
		this.transactions = new TransactionTemplate(transactionManager);
	}

	public SubscriptionCancellationResponse cancel(UUID actorId, UUID subscriptionId, String idempotencyKey) {
		var response = transactions.execute(ignored -> cancelLocally(actorId, subscriptionId, idempotencyKey));
		payos.closeCancelledUpgradeLinks(subscriptionId);
		return response;
	}

	private SubscriptionCancellationResponse cancelLocally(UUID actorId, UUID subscriptionId, String idempotencyKey) {
		validateKey(idempotencyKey);
		repository.lock("subscription-cancel-command:" + actorId + ":" + idempotencyKey);
		var fingerprint = fingerprint(subscriptionId);
		var replay = repository.command(actorId, idempotencyKey);
		if (replay != null) {
			if (!MessageDigest.isEqual(replay.fingerprint().getBytes(StandardCharsets.US_ASCII),
					fingerprint.getBytes(StandardCharsets.US_ASCII))) {
				throw conflict("IDEMPOTENCY_KEY_REUSED", "Idempotency key was reused for another subscription");
			}
			return response(owned(actorId, replay.subscriptionId(), false), replay.cancelledAppointments(),
					replay.revokedCredits());
		}

		accountLock.lock(actorId);
		repository.lock("subscription-cancel:" + subscriptionId);
		var subscription = owned(actorId, subscriptionId, true);
		var now = clock.instant();
		if (!"ACTIVE".equals(subscription.status()) || !subscription.periodEnd().isAfter(now)) {
			throw conflict("SUBSCRIPTION_CANCELLATION_INVALID_STATE",
					"Only an active subscription can be cancelled");
		}
		var live = repository.lockLiveAppointments(actorId, database(now));
		if (live.size() > 1) {
			throw conflict("SUBSCRIPTION_LIVE_SESSION_CONFLICT",
					"Cancellation cannot safely select more than one live appointment");
		}
		var liveAppointment = live.isEmpty() ? null : live.getFirst();
		var cancelledAppointments = cancelFutureAppointments(actorId, now);
		var revokedCredits = cancelledAppointments + revokeUnusedCredits(actorId, subscriptionId, now);
		repository.failPendingUpgrade(subscriptionId, database(now));
		repository.deletePaidEntitlement(actorId, subscriptionId);

		var status = liveAppointment == null ? "CANCELLED" : "CANCEL_PENDING_SESSION_END";
		var liveAppointmentId = liveAppointment == null ? null : liveAppointment.id();
		var transitioned = repository.cancelActive(subscriptionId, status, liveAppointmentId, database(now));
		if (transitioned != 1) throw consistencyConflict();
		repository.recordCancellation(subscriptionId, status, REASON, database(now), actorId);
		repository.insertCommand(actorId, subscriptionId, idempotencyKey, fingerprint, status, database(now),
				liveAppointmentId, cancelledAppointments, revokedCredits);
		return response(owned(actorId, subscriptionId, false), cancelledAppointments, revokedCredits);
	}

	@Transactional
	public OwnSubscriptionResponse current(UUID actorId) {
		finalizePending(actorId, SYSTEM_ACTOR_ID, clock.instant());
		return repository.latestOwn(actorId, database(clock.instant()), clock.instant())
				.orElseGet(() -> new OwnSubscriptionResponse(null, "FREE", "NONE",
				null, null, null, null, null, null, clock.instant()));
	}

	@Scheduled(fixedDelayString = "${mentalbridge.consultation.billing.cancellation-finalize-interval:PT1M}")
	@Transactional
	public void finalizePendingCancellations() {
		var now = clock.instant();
		var owners = repository.ownersWithPendingCancellation();
		owners.forEach(owner -> finalizePending(owner, SYSTEM_ACTOR_ID, now));
	}

	private void finalizePending(UUID ownerId, UUID actorId, Instant now) {
		var pending = repository.lockFinalizablePending(ownerId, database(now));
		for (var subscriptionId : pending) {
			var cancelled = repository.completePending(subscriptionId, database(now));
			if (cancelled != 1) throw consistencyConflict();
			repository.recordPendingCompleted(subscriptionId, database(now), actorId);
		}
	}

	private int cancelFutureAppointments(UUID actorId, Instant now) {
		var appointments = repository.lockFutureAppointments(actorId, database(now));
		for (var appointment : appointments) {
			var cancelled = transitions.cancelForSubscription(appointment.id(), actorId, REASON, now);
			if (cancelled != 1) throw consistencyConflict();
			if (!creditLedger.revokeHeld(appointment.creditId(), appointment.id(), actorId, now)) {
				throw consistencyConflict();
			}
			transitions.recorded(appointment.id(), appointment.status(), "CANCELLED", actorId, REASON, null,
					"REVOKED", now);
		}
		return appointments.size();
	}

	private int revokeUnusedCredits(UUID actorId, UUID subscriptionId, Instant now) {
		var credits = repository.lockUnusedCredits(actorId, subscriptionId);
		for (var creditId : credits) {
			if (!creditLedger.revokeUnused(creditId, actorId, now)) throw consistencyConflict();
		}
		return credits.size();
	}

	private Subscription owned(UUID actorId, UUID subscriptionId, boolean lock) {
		var subscription = repository.subscription(subscriptionId, lock);
		if (subscription == null || !subscription.userId().equals(actorId)) {
			throw new ApiException(HttpStatus.NOT_FOUND, "SUBSCRIPTION_NOT_FOUND", "Subscription was not found");
		}
		return subscription;
	}

	private SubscriptionCancellationResponse response(Subscription subscription, int cancelled, int revoked) {
		return new SubscriptionCancellationResponse(subscription.id(), subscription.planCode(), subscription.status(),
				subscription.periodEnd(), subscription.cancellationRequestedAt(), subscription.cancellationEffectiveAt(),
				subscription.liveAppointmentId(), subscription.liveSessionEndsAt(), cancelled, revoked, clock.instant());
	}

	private void validateKey(String key) {
		if (key == null || key.length() < 16 || key.length() > 128) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_INVALID",
					"Idempotency-Key must contain between 16 and 128 characters");
		}
	}

	private String fingerprint(UUID subscriptionId) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
					.digest(subscriptionId.toString().getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private ApiException conflict(String code, String detail) {
		return new ApiException(HttpStatus.CONFLICT, code, detail);
	}

	private ApiException consistencyConflict() {
		return conflict("SUBSCRIPTION_CANCELLATION_CONFLICT",
				"Subscription cancellation could not be applied safely");
	}

	private OffsetDateTime database(Instant value) {
		return OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
	}

}
