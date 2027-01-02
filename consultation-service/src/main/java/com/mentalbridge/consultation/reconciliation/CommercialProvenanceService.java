package com.mentalbridge.consultation.reconciliation;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.billing.AdminPaymentResponse;
import com.mentalbridge.consultation.earnings.AdminPayoutResponse;

@Service
public class CommercialProvenanceService {

	private static final int FETCH_LIMIT = 100;
	private final CommercialProvenanceRepository repository;
	private final Clock clock;

	CommercialProvenanceService(CommercialProvenanceRepository repository, Clock clock) {
		this.repository = repository;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public AdminCommercialProvenanceResponse provenance(UUID paymentId, UUID subscriptionId, UUID creditId,
			UUID appointmentId, UUID earningId, UUID payoutId) {
		String queryType;
		String queryValue;
		if (paymentId != null) {
			queryType = "PAYMENT";
			queryValue = paymentId.toString();
		} else if (subscriptionId != null) {
			queryType = "SUBSCRIPTION";
			queryValue = subscriptionId.toString();
		} else if (creditId != null) {
			queryType = "CREDIT";
			queryValue = creditId.toString();
		} else if (appointmentId != null) {
			queryType = "APPOINTMENT";
			queryValue = appointmentId.toString();
		} else if (earningId != null) {
			queryType = "EARNING";
			queryValue = earningId.toString();
		} else {
			queryType = "PAYOUT";
			queryValue = payoutId.toString();
		}

		Set<UUID> subscriptionIds = new LinkedHashSet<>();
		if (subscriptionId != null) subscriptionIds.add(subscriptionId);

		Set<UUID> paymentIds = new LinkedHashSet<>();
		if (paymentId != null) {
			paymentIds.add(paymentId);
			var subId = repository.paymentSubscription(paymentId);
			if (subId != null) subscriptionIds.add(subId);
		}

		Set<UUID> payoutIds = new LinkedHashSet<>();
		if (payoutId != null) payoutIds.add(payoutId);

		Set<UUID> earningIds = new LinkedHashSet<>();
		if (earningId != null) earningIds.add(earningId);

		Set<UUID> appointmentIds = new LinkedHashSet<>();
		if (appointmentId != null) appointmentIds.add(appointmentId);

		Set<UUID> creditIds = new LinkedHashSet<>();
		if (creditId != null) creditIds.add(creditId);

		boolean intermediateTruncated = false;

		if ("PAYOUT".equals(queryType)) {
			payoutIds.add(payoutId);
			var relEarnings = repository.payoutEarnings(payoutId, FETCH_LIMIT + 1);
			if (relEarnings.size() > FETCH_LIMIT) intermediateTruncated = true;
			earningIds.addAll(relEarnings.subList(0, Math.min(relEarnings.size(), FETCH_LIMIT)));

			if (!earningIds.isEmpty()) {
				for (var r : repository.earningLinks(earningIds)) {
					if (r.appointmentId() != null) appointmentIds.add(r.appointmentId());
					if (r.creditId() != null) creditIds.add(r.creditId());
				}
			}

			if (resolveOriginatingSubscriptions(creditIds, subscriptionIds)) intermediateTruncated = true;
			if (resolveSubscriptionPayments(subscriptionIds, paymentIds)) intermediateTruncated = true;

		} else if ("EARNING".equals(queryType)) {
			earningIds.add(earningId);
			payoutIds.addAll(repository.earningPayouts(earningId));

			var row = repository.earningLink(earningId);
			if (row != null) {
				if (row.appointmentId() != null) appointmentIds.add(row.appointmentId());
				if (row.creditId() != null) creditIds.add(row.creditId());
			}

			if (resolveOriginatingSubscriptions(creditIds, subscriptionIds)) intermediateTruncated = true;
			if (resolveSubscriptionPayments(subscriptionIds, paymentIds)) intermediateTruncated = true;

		} else if ("APPOINTMENT".equals(queryType)) {
			appointmentIds.add(appointmentId);
			var cId = repository.appointmentCredit(appointmentId);
			if (cId != null) creditIds.add(cId);

			if (resolveOriginatingSubscriptions(creditIds, subscriptionIds)) intermediateTruncated = true;
			if (resolveSubscriptionPayments(subscriptionIds, paymentIds)) intermediateTruncated = true;

			earningIds.addAll(repository.appointmentEarnings(appointmentId));

			if (!earningIds.isEmpty()) {
				payoutIds.addAll(repository.payoutsOfEarnings(earningIds));
			}

		} else if ("CREDIT".equals(queryType)) {
			creditIds.add(creditId);
			if (resolveOriginatingSubscriptions(creditIds, subscriptionIds)) intermediateTruncated = true;
			if (resolveSubscriptionPayments(subscriptionIds, paymentIds)) intermediateTruncated = true;
			if (resolveCreditAppointments(creditIds, appointmentIds)) intermediateTruncated = true;
			if (resolveAppointmentEarnings(appointmentIds, earningIds)) intermediateTruncated = true;
			if (resolveEarningPayouts(earningIds, payoutIds)) intermediateTruncated = true;

		} else if ("PAYMENT".equals(queryType)) {
			paymentIds.add(paymentId);
			var directCredits = repository.directPaymentCredits(paymentId, FETCH_LIMIT + 1);

			if (directCredits.size() > FETCH_LIMIT) {
				intermediateTruncated = true;
				directCredits = directCredits.subList(0, FETCH_LIMIT);
			}
			creditIds.addAll(directCredits);

			if (resolveCreditAppointments(creditIds, appointmentIds)) intermediateTruncated = true;
			if (resolveAppointmentEarnings(appointmentIds, earningIds)) intermediateTruncated = true;
			if (resolveEarningPayouts(earningIds, payoutIds)) intermediateTruncated = true;
		} else if ("SUBSCRIPTION".equals(queryType)) {
			subscriptionIds.add(subscriptionId);
			if (resolveSubscriptionPayments(subscriptionIds, paymentIds)) intermediateTruncated = true;

			if (!subscriptionIds.isEmpty()) {
				var subCredits = repository.paidSubscriptionCredits(subscriptionIds, FETCH_LIMIT + 1);
				if (subCredits.size() > FETCH_LIMIT) {
					intermediateTruncated = true;
					subCredits = subCredits.subList(0, FETCH_LIMIT);
				}

				creditIds.addAll(subCredits);
			}

			if (resolveCreditAppointments(creditIds, appointmentIds)) intermediateTruncated = true;
			if (resolveAppointmentEarnings(appointmentIds, earningIds)) intermediateTruncated = true;
			if (resolveEarningPayouts(earningIds, payoutIds)) intermediateTruncated = true;
		}

		// Load subscriptions
		List<AdminCommercialProvenanceResponse.AdminSubscriptionSummary> subscriptions = Collections.emptyList();
		if (!subscriptionIds.isEmpty()) {
			subscriptions = repository.subscriptions(subscriptionIds, clock.instant(), FETCH_LIMIT + 1);
		}

		// Load payments
		List<AdminPaymentResponse.Item> payments = Collections.emptyList();
		if (!paymentIds.isEmpty()) {
			payments = repository.payments(paymentIds, paymentId, FETCH_LIMIT + 1);
		}

		// Load credits
		List<AdminCommercialProvenanceResponse.AdminCreditSummary> credits = Collections.emptyList();
		if (!creditIds.isEmpty()) {
			credits = repository.credits(creditIds, FETCH_LIMIT + 1);
		}

		// Load appointments
		List<AdminCommercialProvenanceResponse.AdminAppointmentSummary> appointments = Collections.emptyList();
		if (!appointmentIds.isEmpty()) {
			appointments = repository.appointments(appointmentIds, FETCH_LIMIT + 1);
		}

		// Load disputes
		List<AdminCommercialProvenanceResponse.AdminDisputeSummary> disputes = Collections.emptyList();
		if (!appointmentIds.isEmpty()) {
			disputes = repository.disputes(appointmentIds, FETCH_LIMIT + 1);
		}

		// Load earnings
		List<AdminCommercialProvenanceResponse.AdminEarningSummary> earnings = Collections.emptyList();
		if (!earningIds.isEmpty()) {
			earnings = repository.earnings(earningIds, FETCH_LIMIT + 1);
		}

		// Load payouts
		List<AdminPayoutResponse.Item> payouts = Collections.emptyList();
		if (!payoutIds.isEmpty()) {
			payouts = repository.payouts(payoutIds, FETCH_LIMIT + 1);
		}

		boolean anyTruncated = intermediateTruncated
				|| subscriptions.size() > FETCH_LIMIT
				|| payments.size() > FETCH_LIMIT
				|| credits.size() > FETCH_LIMIT
				|| appointments.size() > FETCH_LIMIT
				|| disputes.size() > FETCH_LIMIT
				|| earnings.size() > FETCH_LIMIT
				|| payouts.size() > FETCH_LIMIT;

		if (subscriptions.size() > FETCH_LIMIT) subscriptions = new ArrayList<>(subscriptions.subList(0, FETCH_LIMIT));
		if (payments.size() > FETCH_LIMIT) payments = new ArrayList<>(payments.subList(0, FETCH_LIMIT));
		if (credits.size() > FETCH_LIMIT) credits = new ArrayList<>(credits.subList(0, FETCH_LIMIT));
		if (appointments.size() > FETCH_LIMIT) appointments = new ArrayList<>(appointments.subList(0, FETCH_LIMIT));
		if (disputes.size() > FETCH_LIMIT) disputes = new ArrayList<>(disputes.subList(0, FETCH_LIMIT));
		if (earnings.size() > FETCH_LIMIT) earnings = new ArrayList<>(earnings.subList(0, FETCH_LIMIT));
		if (payouts.size() > FETCH_LIMIT) payouts = new ArrayList<>(payouts.subList(0, FETCH_LIMIT));

		boolean found = !subscriptions.isEmpty() || !payments.isEmpty() || !credits.isEmpty()
				|| !appointments.isEmpty() || !earnings.isEmpty() || !payouts.isEmpty();

		AdminCommercialProvenanceResponse.AdminSubscriptionSummary singleSub =
				subscriptions.isEmpty() ? null : subscriptions.get(0);

		return new AdminCommercialProvenanceResponse(
				clock.instant(),
				queryType,
				queryValue,
				found,
				anyTruncated,
				singleSub,
				subscriptions,
				payments,
				credits,
				appointments,
				disputes,
				earnings,
				payouts);
	}

	private boolean resolveOriginatingSubscriptions(Set<UUID> creditIds, Set<UUID> subscriptionIds) {
		if (creditIds.isEmpty()) return false;
		var creditRows = repository.creditSources(creditIds, FETCH_LIMIT + 1);

		boolean wasTruncated = creditRows.size() > FETCH_LIMIT;
		int limitedSize = Math.min(creditRows.size(), FETCH_LIMIT);
		for (int i = 0; i < limitedSize; i++) {
			var cr = creditRows.get(i);
			if ("PAID".equals(cr.source()) && cr.sourceReference() != null) {
				try {
					subscriptionIds.add(UUID.fromString(cr.sourceReference()));
				} catch (IllegalArgumentException ignored) {
				}
			}
		}

		var upgradeSubs = repository.upgradeSubscriptions(creditIds, FETCH_LIMIT + 1);
		if (upgradeSubs.size() > FETCH_LIMIT) wasTruncated = true;
		limitedSize = Math.min(upgradeSubs.size(), FETCH_LIMIT);
		subscriptionIds.addAll(upgradeSubs.subList(0, limitedSize));
		return wasTruncated;
	}

	private boolean resolveSubscriptionPayments(Set<UUID> subscriptionIds, Set<UUID> paymentIds) {
		if (subscriptionIds.isEmpty()) return false;
		var subPaymentIds = repository.subscriptionPayments(subscriptionIds, FETCH_LIMIT + 1);
		boolean wasTruncated = subPaymentIds.size() > FETCH_LIMIT;
		int limitedSize = Math.min(subPaymentIds.size(), FETCH_LIMIT);
		paymentIds.addAll(subPaymentIds.subList(0, limitedSize));
		return wasTruncated;
	}

	private boolean resolveCreditAppointments(Set<UUID> creditIds, Set<UUID> appointmentIds) {
		if (creditIds.isEmpty()) return false;
		var relatedIds = repository.creditAppointments(creditIds, FETCH_LIMIT + 1);
		appointmentIds.addAll(relatedIds.subList(0, Math.min(relatedIds.size(), FETCH_LIMIT)));
		return relatedIds.size() > FETCH_LIMIT;
	}

	private boolean resolveAppointmentEarnings(Set<UUID> appointmentIds, Set<UUID> earningIds) {
		if (appointmentIds.isEmpty()) return false;
		var relatedIds = repository.appointmentEarnings(appointmentIds, FETCH_LIMIT + 1);
		earningIds.addAll(relatedIds.subList(0, Math.min(relatedIds.size(), FETCH_LIMIT)));
		return relatedIds.size() > FETCH_LIMIT;
	}

	private boolean resolveEarningPayouts(Set<UUID> earningIds, Set<UUID> payoutIds) {
		if (earningIds.isEmpty()) return false;
		var relatedIds = repository.earningPayouts(earningIds, FETCH_LIMIT + 1);
		payoutIds.addAll(relatedIds.subList(0, Math.min(relatedIds.size(), FETCH_LIMIT)));
		return relatedIds.size() > FETCH_LIMIT;
	}
}
