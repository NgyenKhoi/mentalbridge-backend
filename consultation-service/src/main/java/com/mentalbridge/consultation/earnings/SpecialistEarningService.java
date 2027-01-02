package com.mentalbridge.consultation.earnings;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.dispute.AppointmentSettlementGate;

@Service
public class SpecialistEarningService {

	static final String POLICY_VERSION = "specialist-earning-v1";
	static final String CURRENCY = "VND";
	static final int SPECIALIST_SHARE_BPS = 7_000;

	private final SpecialistEarningRepository repository;
	private final PayoutProperties properties;
	private final Clock clock;
	private final AppointmentSettlementGate settlementGate;

	public SpecialistEarningService(SpecialistEarningRepository repository, PayoutProperties properties, Clock clock,
			AppointmentSettlementGate settlementGate) {
		this.repository = repository;
		this.properties = properties;
		this.clock = clock;
		this.settlementGate = settlementGate;
	}

	@Transactional
	public void createForCompletedAppointment(UUID appointmentId) {
		var source = repository.lockCompletedSource(appointmentId);
		if (source.isEmpty() || !settlementGate.earningEligible(appointmentId)) return;
		var value = source.orElseThrow();
		var allocation = value.creditAllocationVnd();
		var availableAt = value.earnedAt().plus(properties.getSettlementHold());
		var now = clock.instant();
		var specialistAmount = Math.multiplyExact(allocation, SPECIALIST_SHARE_BPS) / 10_000;
		var platformAmount = allocation - specialistAmount;
		repository.insertPendingSettlement(value, CURRENCY, allocation, SPECIALIST_SHARE_BPS, specialistAmount,
				platformAmount, "completion:" + value.completionFactId(), POLICY_VERSION, databaseInstant(value.earnedAt()),
				databaseInstant(availableAt), databaseInstant(now));
	}

	private OffsetDateTime databaseInstant(java.time.Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}
}
