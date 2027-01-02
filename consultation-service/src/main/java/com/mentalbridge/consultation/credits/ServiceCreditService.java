package com.mentalbridge.consultation.credits;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.entitlement.CurrentServiceEntitlementService;
import com.mentalbridge.consultation.entitlement.EntitlementSource;
import com.mentalbridge.consultation.entitlement.ServicePackage;
import com.mentalbridge.consultation.credits.ServiceCreditRepository.CreditPeriod;
import com.mentalbridge.consultation.credits.ServiceCreditRepository.CreditState;
import com.mentalbridge.consultation.credits.ServiceCreditRepository.PurchasedPlan;
import com.mentalbridge.consultation.shared.ApiException;

@Service
public class ServiceCreditService {

	static final String CURRENT_POLICY_VERSION = "consultation-credit-v2";
	static final String HISTORICAL_POLICY_VERSION = "consultation-credit-v1";
	static final long CURRENT_CREDIT_ALLOCATION_VND = 300_000;
	private static final int HISTORY_LIMIT = 100;

	private final CurrentServiceEntitlementService entitlements;
	private final ServiceCreditRepository credits;
	private final Clock clock;

	ServiceCreditService(CurrentServiceEntitlementService entitlements, ServiceCreditRepository credits, Clock clock) {
		this.entitlements = entitlements;
		this.credits = credits;
		this.clock = clock;
	}

	@Transactional
	public ServiceCreditResponse current(UUID accountId) {
		var summary = entitlements.summary(accountId);
		var entitlement = summary.entitlement();
		var purchasedPlan = summary.grant() == null ? null : purchasedPlan(summary.grant());
		CreditPeriod period = null;
		if (entitlement.packageCode() != ServicePackage.FREE) {
			period = ensurePeriod(entitlement, purchasedPlan);
		}
		return response(accountId, entitlement.packageCode(), entitlement.source(), entitlement.sourceReference(),
				entitlement.effectiveFrom(), entitlement.effectiveUntil(), period, summary.state(),
				period != null && purchasedPlan.supportPlanEnabled(), entitlement.decidedAt());
	}

	@Transactional
	public void transition(UUID accountId, UUID creditId, UUID appointmentId, CreditEventType eventType,
			String idempotencyKey) {
		if (eventType == CreditEventType.PROVISIONED || eventType == CreditEventType.ADJUSTED_RELEASED
				|| eventType == CreditEventType.REVOKED || idempotencyKey == null
				|| idempotencyKey.length() < 16 || idempotencyKey.length() > 128) {
			throw new IllegalArgumentException("A valid transition and idempotency key are required");
		}
		var replay = credits.findCommand(accountId, idempotencyKey);
		if (replay.isPresent()) {
			var command = replay.orElseThrow();
			if (command.creditId().equals(creditId) && command.eventType() == eventType
					&& command.appointmentId().equals(appointmentId)) return;
			throw conflict("IDEMPOTENCY_KEY_REUSED", "Idempotency key was reused for another credit transition");
		}
		var commandTime = clock.instant();
		var credit = credits.lockCreditState(creditId, accountId)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SERVICE_CREDIT_NOT_FOUND",
						"Service credit was not found"));
		if (eventType == CreditEventType.HELD && !credit.periodEnd().isAfter(commandTime)) {
			throw conflict("SERVICE_CREDIT_PERIOD_EXPIRED", "Service credit period has ended");
		}
		var nextState = nextState(credit, appointmentId, eventType);
		// ADR 0005: available credits expire at their source period end, so a late release cannot revive one.
		if (nextState.equals("AVAILABLE") && !credit.periodEnd().isAfter(commandTime)) nextState = "EXPIRED";
		var nextAppointment = eventType == CreditEventType.RELEASED ? null : appointmentId;
		credits.updateState(creditId, nextState, nextAppointment, commandTime);
		credits.insertTransitionLedger(creditId, accountId, eventType, appointmentId, idempotencyKey, commandTime);
	}

	@Transactional
	public boolean adjustRelease(UUID accountId, UUID creditId, UUID appointmentId, String idempotencyKey) {
		var replay = credits.findAdjustment(accountId, idempotencyKey);
		if (replay.isPresent()) {
			var existing = replay.orElseThrow();
			if (existing.creditId().equals(creditId) && existing.appointmentId().equals(appointmentId)) return true;
			throw conflict("IDEMPOTENCY_KEY_REUSED", "Idempotency key was reused for another credit adjustment");
		}
		var credit = credits.lockAdjustmentCredit(creditId, accountId)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SERVICE_CREDIT_NOT_FOUND",
						"Service credit was not found"));
		if (credit.state().equals("AVAILABLE")) return false;
		// Another appointment on the credit proves that this one gave it back and the user booked with it again.
		if (credit.appointmentId() != null && !appointmentId.equals(credit.appointmentId())) return false;
		if (!java.util.Set.of("CONSUMED", "FORFEITED").contains(credit.state())) {
			throw conflict("SERVICE_CREDIT_ADJUSTMENT_CONFLICT", "Service credit cannot be released by this adjustment");
		}
		credits.releaseAdjusted(creditId, accountId, appointmentId, idempotencyKey, clock.instant());
		return true;
	}

	private String nextState(CreditState credit, UUID appointmentId, CreditEventType eventType) {
		return switch (eventType) {
			case HELD -> {
				if (!credit.state().equals("AVAILABLE")) throw invalidTransition();
				yield "HELD";
			}
			case RELEASED -> {
				assertHeldBy(credit, appointmentId);
				yield "AVAILABLE";
			}
			case CONSUMED -> {
				assertHeldBy(credit, appointmentId);
				yield "CONSUMED";
			}
			case FORFEITED -> {
				assertHeldBy(credit, appointmentId);
				yield "FORFEITED";
			}
			case PROVISIONED, ADJUSTED_RELEASED, REVOKED -> throw new IllegalArgumentException("Transition is not available here");
		};
	}

	private void assertHeldBy(CreditState credit, UUID appointmentId) {
		if (!credit.state().equals("HELD") || !appointmentId.equals(credit.appointmentId())) throw invalidTransition();
	}

	private ApiException invalidTransition() {
		return conflict("SERVICE_CREDIT_TRANSITION_CONFLICT", "Service credit cannot make that transition");
	}

	private CreditPeriod ensurePeriod(CurrentServiceEntitlementService.EntitlementDecision entitlement,
			PurchasedPlan purchasedPlan) {
		credits.insertPeriod(entitlement, purchasedPlan.planVersion(), CURRENT_POLICY_VERSION,
				allocation(CURRENT_POLICY_VERSION, entitlement.packageCode()), purchasedPlan.creditAllocation(),
				clock.instant());

		var period = findPeriod(entitlement, purchasedPlan.planVersion());
		if (period.source() != entitlement.source() || !period.sourceReference().equals(entitlement.sourceReference())) {
			throw conflict("CREDIT_PERIOD_PROVENANCE_CONFLICT",
					"The entitlement period already has different credit provenance");
		}
		var target = allocation(period.creditPolicyVersion(), entitlement.packageCode());
		if (period.allocatedCount() > target) {
			throw conflict("SUBSCRIPTION_DOWNGRADE_NOT_SUPPORTED", "Credit entitlement cannot be downgraded in place");
		}
		if (period.allocatedCount() < target) {
			credits.raiseAllocation(period.id(), entitlement.packageCode(), target, period.allocatedCount(), clock.instant());
			period = findPeriod(entitlement, purchasedPlan.planVersion());
		}
		for (int ordinal = 1; ordinal <= target; ordinal++) provision(period, ordinal);
		return period;
	}

	private PurchasedPlan purchasedPlan(CurrentServiceEntitlementService.EntitlementDecision entitlement) {
		var established = credits.findEstablishedPlan(entitlement);
		if (entitlement.source() == EntitlementSource.DEMO) {
			return established.orElse(new PurchasedPlan(entitlement.policyVersion(), CURRENT_CREDIT_ALLOCATION_VND,
					entitlement.packageCode() != ServicePackage.FREE));
		}
		var purchased = credits.findPurchasedPlan(entitlement)
				.orElseThrow(this::entitlementUnavailable);
		if (established.isPresent() && (!established.orElseThrow().planVersion().equals(purchased.planVersion())
				|| established.orElseThrow().creditAllocation() != purchased.creditAllocation())) {
			throw entitlementUnavailable();
		}
		return purchased;
	}

	private ApiException entitlementUnavailable() {
		return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "ENTITLEMENT_UNAVAILABLE",
				"Current entitlement could not be verified");
	}

	private CreditPeriod findPeriod(CurrentServiceEntitlementService.EntitlementDecision entitlement, String planVersion) {
		return credits.lockPeriod(entitlement, planVersion);
	}

	private void provision(CreditPeriod period, int ordinal) {
		var inserted = credits.insertCredit(period.id(), ordinal, clock.instant());
		inserted.ifPresent(id -> credits.insertProvisionLedger(id, period.id(), ordinal, clock.instant()));
	}

	private ServiceCreditResponse response(UUID accountId, ServicePackage packageCode, EntitlementSource source,
			String sourceReference, Instant periodStart, Instant periodEnd, CreditPeriod period,
			CurrentServiceEntitlementService.EntitlementState entitlementState, boolean supportPlanEnabled, Instant decidedAt) {
		var counts = period == null ? Map.<String, Integer>of() : credits.countByState(period.id());
		var released = credits.countReleased(accountId);
		var history = history(accountId);
		var balance = new ServiceCreditResponse.Balance(counts.getOrDefault("AVAILABLE", 0),
				counts.getOrDefault("HELD", 0) + counts.getOrDefault("UPGRADE_HELD", 0),
				counts.getOrDefault("CONSUMED", 0), counts.getOrDefault("FORFEITED", 0)
						+ counts.getOrDefault("EXPIRED", 0) + counts.getOrDefault("REVOKED", 0),
				period == null ? 0 : period.allocatedCount(), released);
		var activeReservations = activeReservations(accountId);
		var maximumReservations = reservationLimit(packageCode);
		var capacity = new ServiceCreditResponse.ReservationCapacity(activeReservations, maximumReservations,
				Math.max(0, maximumReservations - activeReservations));
		return new ServiceCreditResponse(accountId, packageCode, entitlementState, supportPlanEnabled,
				source, sourceReference, periodStart, periodEnd,
				period == null ? CURRENT_POLICY_VERSION : period.creditPolicyVersion(), balance, capacity, history,
				decidedAt);
	}

	private int activeReservations(UUID accountId) {
		return credits.countActiveReservations(accountId);
	}

	private List<ServiceCreditResponse.LedgerEvent> history(UUID accountId) {
		return credits.history(accountId, HISTORY_LIMIT);
	}

	private int allocation(String policyVersion, ServicePackage packageCode) {
		if (packageCode == ServicePackage.FREE) return 0;
		return switch (policyVersion) {
			case HISTORICAL_POLICY_VERSION -> packageCode == ServicePackage.PLUS ? 1 : 3;
			case CURRENT_POLICY_VERSION -> packageCode == ServicePackage.PLUS ? 4 : 10;
			default -> throw new IllegalStateException("Unsupported consultation-credit policy: " + policyVersion);
		};
	}

	private int reservationLimit(ServicePackage packageCode) {
		return switch (packageCode) {
			case FREE -> 0;
			case PLUS -> 2;
			case PREMIUM -> 4;
		};
	}

	private ApiException conflict(String code, String message) {
		return new ApiException(HttpStatus.CONFLICT, code, message);
	}
}
