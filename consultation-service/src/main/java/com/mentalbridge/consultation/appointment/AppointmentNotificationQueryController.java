package com.mentalbridge.consultation.appointment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mentalbridge.consultation.appointment.AppointmentNotificationEligibilityService.NotificationEligibility;
import com.mentalbridge.consultation.shared.ApiException;

@RestController
@RequestMapping("/internal/v1/appointments")
public class AppointmentNotificationQueryController {

	private final AppointmentNotificationEligibilityService eligibility;
	private final AppointmentNotificationProperties properties;

	public AppointmentNotificationQueryController(AppointmentNotificationEligibilityService eligibility,
			AppointmentNotificationProperties properties) {
		this.eligibility = eligibility;
		this.properties = properties;
	}

	@GetMapping("/{appointmentId}/notification-eligibility")
	public NotificationEligibility get(@PathVariable UUID appointmentId,
			@RequestParam long appointmentVersion,
			@RequestHeader(name = "X-MentalBridge-Service-Token", required = false) String serviceToken) {
		requireServiceToken(serviceToken);
		return eligibility.eligibility(appointmentId, appointmentVersion);
	}

	private void requireServiceToken(String supplied) {
		var expected = properties.serviceToken();
		if (supplied == null || expected == null || expected.isBlank()
				|| !MessageDigest.isEqual(supplied.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "SERVICE_AUTHENTICATION_REQUIRED",
					"Service authentication is required");
		}
	}
}
