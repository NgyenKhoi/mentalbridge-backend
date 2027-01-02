package com.mentalbridge.consultation.appointment;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.shared.ApiException;

@Service
public class ConsultationBriefAppointmentContextService {

	private final AppointmentRepository appointments;

	ConsultationBriefAppointmentContextService(AppointmentRepository appointments) {
		this.appointments = appointments;
	}

	@Transactional(readOnly = true)
	public ConsultationBriefAppointmentContext read(UUID appointmentId, UUID actorId,
			boolean user, boolean specialist) {
		return appointments.findBriefContext(appointmentId, actorId, user, specialist)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_NOT_FOUND",
						"The appointment was not found"));
	}
}
