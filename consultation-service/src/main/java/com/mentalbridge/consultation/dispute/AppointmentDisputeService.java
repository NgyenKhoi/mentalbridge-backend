package com.mentalbridge.consultation.dispute;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.credits.ServiceCreditService;
import com.mentalbridge.consultation.dispute.AppointmentDisputeRepository.Dispute;
import com.mentalbridge.consultation.dispute.AppointmentDisputeRepository.ParticipantAppointment;
import com.mentalbridge.consultation.dispute.AppointmentDisputeRepository.SettlementAppointment;
import com.mentalbridge.consultation.shared.ApiException;

@Service
public class AppointmentDisputeService {

	static final Duration OPEN_WINDOW = Duration.ofHours(24);
	private static final int ADMIN_LIMIT = 100;

	private final AppointmentDisputeRepository disputes;
	private final ServiceCreditService credits;
	private final DisputeEvidenceImageService evidenceImages;
	private final Clock clock;

	AppointmentDisputeService(AppointmentDisputeRepository disputes, ServiceCreditService credits,
			DisputeEvidenceImageService evidenceImages, Clock clock) {
		this.disputes = disputes;
		this.credits = credits;
		this.evidenceImages = evidenceImages;
		this.clock = clock;
	}

	@Transactional
	public AppointmentDisputeResponse open(UUID actorId, String actorRole, UUID appointmentId,
			String idempotencyKey, OpenAppointmentDisputeRequest request) {
		var replay = findOpenCommand(actorId, idempotencyKey);
		if (replay != null) {
			if (!replay.appointmentId().equals(appointmentId)
					|| !replay.reasonCode().equals(request.reasonCode().name())
					|| !java.util.Objects.equals(replay.evidenceType(), name(request.evidenceType()))
					|| !sameInstant(replay.evidenceOccurredAt(), request.evidenceOccurredAt())) {
				throw conflict("IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was already used for another dispute command");
			}
			return visibleTo(actorRole, replay);
		}
		if (!List.of("USER", "SPECIALIST").contains(actorRole)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "APPOINTMENT_DISPUTE_PARTICIPANT_REQUIRED",
					"Only an appointment participant can open a dispute");
		}
		if (request.reasonCode() == OpenAppointmentDisputeRequest.ReasonCode.SPECIALIST_CONDUCT
				&& !"USER".equals(actorRole)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "APPOINTMENT_DISPUTE_REASON_INVALID",
					"Only the user can report specialist conduct");
		}
		var target = lockParticipantAppointment(actorId, actorRole, appointmentId);
		var now = clock.instant();
		if (target.sessionOutcome() == null || target.sessionSettledAt() == null
				|| !List.of("SESSION_ENDED", "COMPLETED").contains(target.status())) {
			throw conflict("APPOINTMENT_DISPUTE_NOT_ELIGIBLE", "The appointment has no eligible settled session outcome");
		}
		var eligibleUntil = target.sessionSettledAt().plus(OPEN_WINDOW);
		if (now.isAfter(eligibleUntil)) {
			throw conflict("APPOINTMENT_DISPUTE_WINDOW_EXPIRED", "The appointment dispute window has expired");
		}
		if (request.evidenceOccurredAt() != null
				&& (request.evidenceType() == null || request.evidenceOccurredAt().isAfter(now)
						|| request.evidenceOccurredAt().isBefore(target.start().minus(Duration.ofHours(1)))
						|| request.evidenceOccurredAt().isAfter(target.end().plus(Duration.ofHours(1))))) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "APPOINTMENT_DISPUTE_EVIDENCE_INVALID",
					"Evidence metadata must identify a bounded appointment-time operational fact");
		}
		if (request.evidenceType() != null && request.evidenceOccurredAt() == null) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "APPOINTMENT_DISPUTE_EVIDENCE_INVALID",
					"Evidence type and occurrence time must be supplied together");
		}
		var id = UUID.randomUUID();
		var inserted = disputes.insertDispute(id, appointmentId, target.version(), actorId, actorRole,
				request.reasonCode().name(), name(request.evidenceType()), request.evidenceOccurredAt(), now, eligibleUntil,
				idempotencyKey);
		if (inserted == 0) throw conflict("APPOINTMENT_DISPUTE_ALREADY_EXISTS", "The appointment already has a dispute");
		return visibleTo(actorRole, findParticipant(actorId, actorRole, appointmentId));
	}

	@Transactional(readOnly = true)
	public AppointmentDisputeResponse participant(UUID actorId, String actorRole, UUID appointmentId) {
		return visibleTo(actorRole, findParticipant(actorId, actorRole, appointmentId));
	}

	@Transactional(readOnly = true)
	public AppointmentDisputeResponse.ListResponse adminList(String status) {
		if (!List.of("OPEN", "RESOLVED").contains(status)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "APPOINTMENT_DISPUTE_STATUS_INVALID",
					"Dispute status must be OPEN or RESOLVED");
		}
		var items = disputes.listByStatus(status, ADMIN_LIMIT);
		return new AppointmentDisputeResponse.ListResponse(evidenceImages.attach(items), items.size(), clock.instant());
	}

	@Transactional
	public AppointmentDisputeResponse resolve(UUID adminId, UUID disputeId, long expectedVersion,
			String idempotencyKey, ResolveAppointmentDisputeRequest request) {
		var dispute = lockDispute(disputeId);
		if (dispute.status().equals("RESOLVED")) {
			if (idempotencyKey.equals(dispute.resolutionKey())
					&& request.outcome().name().equals(dispute.resolutionOutcome())
					&& request.reasonCode().name().equals(dispute.resolutionReason())) return adminView(disputeId);
			throw conflict("APPOINTMENT_DISPUTE_ALREADY_RESOLVED", "The dispute already has an immutable resolution");
		}
		if (dispute.version() != expectedVersion) {
			throw new ApiException(HttpStatus.PRECONDITION_FAILED, "APPOINTMENT_DISPUTE_VERSION_MISMATCH",
					"The dispute version is stale");
		}
		validateResolution(request);
		var target = lockAppointment(dispute.appointmentId());
		var creditAction = "NONE";
		if (request.outcome() == ResolveAppointmentDisputeRequest.Outcome.RELEASE_USER_CREDIT) {
			creditAction = credits.adjustRelease(target.userId(), target.creditId(), target.id(),
					"dispute-adjust:" + dispute.id()) ? "ADJUSTED_RELEASED" : "ALREADY_AVAILABLE";
		}
		var now = clock.instant();
		disputes.resolve(disputeId, expectedVersion, adminId, request.outcome().name(), request.reasonCode().name(),
				target.status(), target.sessionOutcome(), creditAction, idempotencyKey, now);
		return adminView(disputeId);
	}

	private AppointmentDisputeResponse visibleTo(String actorRole, AppointmentDisputeResponse dispute) {
		return "USER".equals(actorRole) ? evidenceImages.attach(List.of(dispute)).getFirst() : dispute;
	}

	private AppointmentDisputeResponse adminView(UUID disputeId) {
		return evidenceImages.attach(List.of(find(disputeId))).getFirst();
	}

	private void validateResolution(ResolveAppointmentDisputeRequest request) {
		var uphold = request.outcome() == ResolveAppointmentDisputeRequest.Outcome.UPHOLD_RECORDED_OUTCOME;
		var matching = request.reasonCode() == ResolveAppointmentDisputeRequest.ReasonCode.EVIDENCE_SUPPORTS_RECORDED_OUTCOME;
		if (uphold != matching) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "APPOINTMENT_DISPUTE_RESOLUTION_INVALID",
					"Resolution outcome and reason are inconsistent");
		}
	}

	private AppointmentDisputeResponse findParticipant(UUID actorId, String actorRole, UUID appointmentId) {
		return disputes.findForParticipant(actorId, actorRole, appointmentId).orElseThrow(() -> notFound());
	}

	private AppointmentDisputeResponse findOpenCommand(UUID actorId, String key) {
		return disputes.findByOpenCommand(actorId, key).orElse(null);
	}

	private AppointmentDisputeResponse find(UUID disputeId) {
		return disputes.findById(disputeId).orElseThrow(() -> notFound());
	}

	private ParticipantAppointment lockParticipantAppointment(UUID actorId, String role, UUID appointmentId) {
		return disputes.lockParticipantAppointment(actorId, role, appointmentId).orElseThrow(() -> notFound());
	}

	private Dispute lockDispute(UUID disputeId) {
		return disputes.lockDispute(disputeId).orElseThrow(() -> notFound());
	}

	private SettlementAppointment lockAppointment(UUID appointmentId) {
		return disputes.lockAppointment(appointmentId);
	}

	private String name(Enum<?> value) { return value == null ? null : value.name(); }

	private boolean sameInstant(Instant persisted, Instant requested) {
		return persisted == null ? requested == null
				: requested != null && persisted.equals(requested.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
	}

	private ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_DISPUTE_NOT_FOUND", "The dispute was not found");
	}

	private ApiException conflict(String code, String message) { return new ApiException(HttpStatus.CONFLICT, code, message); }

}
