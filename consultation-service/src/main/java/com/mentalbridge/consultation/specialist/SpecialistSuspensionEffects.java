package com.mentalbridge.consultation.specialist;

import java.time.Instant;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.mentalbridge.consultation.appointment.AppointmentTransitions;
import com.mentalbridge.consultation.credits.ServiceCreditLedger;
import com.mentalbridge.consultation.shared.ApiException;
import com.mentalbridge.consultation.specialist.SpecialistAccountLifecycleRepository.SpecialistAppointmentHold;

@Service
class SpecialistSuspensionEffects {

	private static final String CANCELLATION_REASON = "SPECIALIST_SUSPENDED";

	private final SpecialistAccountLifecycleRepository lifecycle;
	private final AppointmentTransitions transitions;
	private final ServiceCreditLedger credits;

	SpecialistSuspensionEffects(SpecialistAccountLifecycleRepository lifecycle, AppointmentTransitions transitions,
			ServiceCreditLedger credits) {
		this.lifecycle = lifecycle;
		this.transitions = transitions;
		this.credits = credits;
	}

	Effects apply(UUID specialistAccountId, UUID adminAccountId, Instant now) {
		var withdrawnSlots = lifecycle.withdrawFutureActiveSlots(specialistAccountId, now);
		var appointments = lifecycle.lockUpcomingSpecialistAppointments(specialistAccountId, now);
		for (var appointment : appointments) cancelAndRelease(appointment, adminAccountId, now);
		return new Effects(withdrawnSlots, appointments.size(), appointments.size());
	}

	private void cancelAndRelease(SpecialistAppointmentHold appointment, UUID adminAccountId, Instant now) {
		var cancelled = transitions.cancelForSpecialistSuspension(appointment.id(), CANCELLATION_REASON,
				adminAccountId, now);
		if (cancelled != 1) throw consistencyConflict();

		if (!credits.releaseHeld(appointment.creditId(), appointment.id(), appointment.userId(),
				"specialist-suspension:" + appointment.id(), now)) throw consistencyConflict();

		transitions.recorded(appointment.id(), appointment.status(), "CANCELLED", adminAccountId,
				CANCELLATION_REASON, null, "RELEASED", now);
	}

	private ApiException consistencyConflict() {
		return new ApiException(HttpStatus.CONFLICT, "SPECIALIST_SUSPENSION_CREDIT_CONFLICT",
				"A future appointment credit could not be released safely");
	}

	record Effects(int withdrawnAvailabilitySlots, int cancelledAppointments, int releasedCredits) {
		static Effects none() {
			return new Effects(0, 0, 0);
		}
	}
}
