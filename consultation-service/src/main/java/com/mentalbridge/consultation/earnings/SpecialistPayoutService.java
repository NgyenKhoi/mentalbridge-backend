package com.mentalbridge.consultation.earnings;

import java.time.Clock;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.shared.ApiException;

@Service
public class SpecialistPayoutService {

	private final SpecialistEarningRepository repository;
	private final PayoutProperties properties;
	private final PayoutDestinationService destinations;
	private final PayoutTransactions transactions;
	private final PayoutProvider provider;
	private final Clock clock;

	public SpecialistPayoutService(SpecialistEarningRepository repository, PayoutProperties properties, PayoutDestinationService destinations,
			PayoutTransactions transactions, PayoutProvider provider, Clock clock) {
		this.repository = repository;
		this.properties = properties;
		this.destinations = destinations;
		this.transactions = transactions;
		this.provider = provider;
		this.clock = clock;
	}

	public SpecialistEarningsResponse.Destination saveDestination(UUID specialistId, SavePayoutDestinationRequest request) {
		assertApprovedSpecialist(specialistId);
		return destinations.save(specialistId, request);
	}

	@Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
	public SpecialistEarningsResponse requestPayout(UUID specialistId, UUID destinationId, String idempotencyKey) {
		return requestPayout(specialistId, destinationId, null, idempotencyKey);
	}

	@Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
	public SpecialistEarningsResponse requestPayout(UUID specialistId, UUID destinationId, Long amountVnd, String idempotencyKey) {
		assertApprovedSpecialist(specialistId);
		var prepared = transactions.prepare(specialistId, destinationId, amountVnd, idempotencyKey);
		if (prepared.submit()) {
			var result = provider.submit(prepared.provider(), prepared.command());
			transactions.reconcile(prepared.payoutId(), prepared.attemptId(), result);
		}
		return earnings(specialistId);
	}

	@Transactional
	public SpecialistEarningsResponse earnings(UUID specialistId) {
		assertApprovedSpecialist(specialistId);
		transactions.promoteSettledEarnings(specialistId);
		var totals = repository.balance(specialistId);
		var destination = destinations.currentForEarnings(specialistId);
		var earnings = repository.recentEarnings(specialistId);
		var payouts = repository.recentPayouts(specialistId);
		return new SpecialistEarningsResponse("VND", SpecialistEarningService.POLICY_VERSION,
				"DISABLED".equals(properties.getMode()) ? null : properties.getMode(),
				(int) properties.getSettlementHold().toDays(), properties.getMinimumWithdrawalVnd(), clock.instant(),
				totals, destination, earnings, payouts, new SpecialistEarningsResponse.Availability(properties.getMode(),
						properties.ready(), properties.ready() ? null : ("DISABLED".equals(properties.getMode())
								? "REAL_PAYOUT_DISABLED" : "PAYOUT_PROVIDER_UNAVAILABLE")));
	}

	private void assertApprovedSpecialist(UUID specialistId) {
		var approved = repository.approvalStatus(specialistId);
		if (approved.isEmpty() || !approved.orElseThrow().equals("APPROVED")) {
			throw new ApiException(HttpStatus.FORBIDDEN, "SPECIALIST_EARNINGS_ACCESS_DENIED",
					"Specialist earnings are unavailable");
		}
	}

	@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
	record PayoutDestinationDetails(String accountReference, String accountHolderName, String bankCode) {
	}

}
