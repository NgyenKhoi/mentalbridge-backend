package com.mentalbridge.consultation.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;

import com.mentalbridge.consultation.appointment.AppointmentStatusOutbox;
import com.mentalbridge.consultation.credits.CreditEventType;
import com.mentalbridge.consultation.credits.ServiceCreditService;
import com.mentalbridge.consultation.earnings.SpecialistEarningService;

class VideoCompletionReconcileTests {

	private final Instant start = Instant.parse("2026-12-21T10:00:00Z");
	private final VideoAppointmentRepository appointments = mock(VideoAppointmentRepository.class);
	private final VideoRoomRepository rooms = mock(VideoRoomRepository.class);
	private final VideoEventRepository events = mock(VideoEventRepository.class);
	private final VideoConfirmationRepository confirmations = mock(VideoConfirmationRepository.class);
	private final ServiceCreditService credits = mock(ServiceCreditService.class);
	private final SpecialistEarningService earnings = mock(SpecialistEarningService.class);
	private final VideoCompletionTransactions transactions = new VideoCompletionTransactions(mock(VideoSessionTransactions.class),
			appointments, rooms, events, confirmations, credits, earnings, mock(AppointmentStatusOutbox.class),
			mock(EntityManager.class), Clock.fixed(start.plusSeconds(20), ZoneOffset.UTC));

	@Test
	void shortCommonAttendanceWithSpecialistConfirmationCompletesAndCreatesEarning() {
		var appointment = endedAppointment(List.of(0L, 10L, 0L, 10L, 10L));

		transactions.reconcile(appointment.id);

		assertThat(appointment.status).isEqualTo("COMPLETED");
		assertThat(appointment.outcomeReason).isEqualTo("EVIDENCE_REQUIREMENTS_MET");
		verify(credits).transition(appointment.userId, appointment.creditId, appointment.id, CreditEventType.CONSUMED,
				"session-settle:" + appointment.id);
		verify(earnings).createForCompletedAppointment(appointment.id);
	}

	@Test
	void noCommonAttendanceDoesNotComplete() {
		// user leaves at 5 s, specialist joins at 6 s: both paired, zero overlap
		var appointment = endedAppointment(List.of(0L, 5L, 6L, 10L, 10L));

		transactions.reconcile(appointment.id);

		assertThat(appointment.status).isEqualTo("SESSION_ENDED");
		assertThat(appointment.completionFactId).isNull();
		verify(credits, never()).transition(any(), any(), any(), any(), anyString());
		verify(earnings, never()).createForCompletedAppointment(any());
	}

	/** times = userJoin, userLeft, specialistJoin, specialistLeft, endedAt (seconds after start). */
	private VideoAppointment endedAppointment(List<Long> times) {
		var appointment = new VideoAppointment();
		appointment.id = UUID.randomUUID();
		appointment.userId = UUID.randomUUID();
		appointment.specialistId = UUID.randomUUID();
		appointment.creditId = UUID.randomUUID();
		appointment.modality = "IN_APP_VIDEO";
		appointment.status = "SESSION_ENDED";
		appointment.policy = VideoSessionTransactions.POLICY;
		appointment.startsAt = start;
		appointment.endsAt = start.plusSeconds(3600);
		appointment.endedAt = start.plusSeconds(times.get(4));
		var room = new VideoRoom(appointment.id, start);
		room.state = "CLOSED";
		var evidence = new ArrayList<VideoEvent>();
		evidence.add(event("u", "USER", "participant_joined", times.get(0)));
		evidence.add(event("u", "USER", "participant_left", times.get(1)));
		evidence.add(event("s", "SPECIALIST", "participant_joined", times.get(2)));
		evidence.add(event("s", "SPECIALIST", "participant_left", times.get(3)));
		when(appointments.lock(appointment.id)).thenReturn(Optional.of(appointment));
		when(confirmations.findById(appointment.id)).thenReturn(Optional.of(
				new VideoConfirmation(appointment, appointment.specialistId, "finish", start.plusSeconds(times.get(4)))));
		when(rooms.findById(appointment.id)).thenReturn(Optional.of(room));
		when(events.findByAppointmentId(appointment.id)).thenReturn(evidence);
		when(appointments.specialistApproved(appointment.specialistId)).thenReturn(Optional.of(true));
		when(appointments.creditState(appointment.creditId, appointment.id)).thenReturn(Optional.of("HELD"));
		return appointment;
	}

	private VideoEvent event(String sid, String role, String type, long seconds) {
		return new VideoEvent(UUID.randomUUID(), new VideoProvider.VerifiedVideoEvent(UUID.randomUUID().toString(),
				type, "opaque-room", "r", role, sid, start.plusSeconds(seconds)), role, start.plusSeconds(seconds));
	}
}
