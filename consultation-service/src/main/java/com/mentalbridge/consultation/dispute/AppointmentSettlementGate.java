package com.mentalbridge.consultation.dispute;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AppointmentSettlementGate {

	private final AppointmentDisputeRepository disputes;

	AppointmentSettlementGate(AppointmentDisputeRepository disputes) {
		this.disputes = disputes;
	}

	@Transactional(readOnly = true)
	public boolean earningEligible(UUID appointmentId) {
		return disputes.earningEligible(appointmentId);
	}
}
