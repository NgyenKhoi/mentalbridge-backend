package com.mentalbridge.care.consultationbrief;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.mentalbridge.care.consultationbrief.ConsultationBriefRepository.BriefRow;
import com.mentalbridge.care.consultationbrief.ConsultationBriefRepository.GrantRow;
import com.mentalbridge.care.consultationbrief.ConsultationBriefRepository.SnapshotRow;
import com.mentalbridge.care.shared.ApiException;
import com.mentalbridge.care.support.SupportEvaluationV2Service;

@Service
public class ConsultationBriefService {

	private final AppointmentContextClient appointments;
	private final SupportEvaluationV2Service supportEvaluations;
	private final ConsultationBriefRepository records;
	private final ConsultationBriefAiDraftRepository aiDrafts;
	private final TransactionTemplate transactions;
	private final Clock clock;

	public ConsultationBriefService(AppointmentContextClient appointments,
			SupportEvaluationV2Service supportEvaluations, ConsultationBriefRepository records,
			ConsultationBriefAiDraftRepository aiDrafts, TransactionTemplate transactions, Clock clock) {
		this.appointments = appointments;
		this.supportEvaluations = supportEvaluations;
		this.records = records;
		this.aiDrafts = aiDrafts;
		this.transactions = transactions;
		this.clock = clock;
	}

	public BriefView saveDraft(UUID userId, String bearerToken, UUID correlationId, UUID appointmentId,
			Long expectedVersion, SaveDraftCommand command) {
		var context = appointments.get(appointmentId, bearerToken, correlationId);
		requireOwnerConfirmed(context, userId);
		return transactions.execute(status -> saveDraft(context, userId, correlationId, expectedVersion, command));
	}

	public ScreeningContextList screeningContexts(UUID userId) {
		var choices = supportEvaluations.recentEvaluations(userId).stream()
				.map(reference -> new ScreeningContextChoice(reference.id(), reference.evaluatedAt(),
						screening(userId, reference.id()))).toList();
		return new ScreeningContextList(choices, choices.size());
	}

	public BriefView own(UUID userId, String bearerToken, UUID correlationId, UUID appointmentId) {
		var context = appointments.get(appointmentId, bearerToken, correlationId);
		if (!context.userAccountId().equals(userId)) throw notFound();
		return transactions.execute(status -> ownView(appointmentId, userId));
	}

	public BriefView approve(UUID userId, String bearerToken, UUID correlationId, UUID appointmentId,
			long expectedVersion) {
		var context = appointments.get(appointmentId, bearerToken, correlationId);
		requireOwnerConfirmed(context, userId);
		return transactions.execute(status -> approve(context, userId, correlationId, expectedVersion));
	}

	public BriefView revoke(UUID userId, String bearerToken, UUID correlationId, UUID appointmentId,
			long expectedVersion) {
		var context = appointments.get(appointmentId, bearerToken, correlationId);
		if (!context.userAccountId().equals(userId)) throw notFound();
		return transactions.execute(status -> revoke(context, userId, correlationId, expectedVersion));
	}

	public void delete(UUID userId, String bearerToken, UUID correlationId, UUID appointmentId,
			long expectedVersion) {
		var context = appointments.get(appointmentId, bearerToken, correlationId);
		if (!context.userAccountId().equals(userId)) throw notFound();
		transactions.executeWithoutResult(status -> delete(context, userId, correlationId, expectedVersion));
	}

	public SpecialistBriefView specialist(UUID specialistId, String bearerToken, UUID correlationId,
			UUID appointmentId) {
		AppointmentContext context;
		try {
			context = appointments.get(appointmentId, bearerToken, correlationId);
		}
		catch (ApiException exception) {
			transactions.executeWithoutResult(status -> audit(appointmentId, null, specialistId, "SPECIALIST", "READ",
					"DENIED", exception.code().equals("APPOINTMENT_CONTEXT_UNAVAILABLE")
							? "APPOINTMENT_AUTHORITY_UNAVAILABLE" : "APPOINTMENT_AUTHORITY_DENIED",
					correlationId, clock.instant()));
			throw exception;
		}
		if (!context.specialistAccountId().equals(specialistId)) {
			transactions.executeWithoutResult(status -> audit(appointmentId, null, specialistId, "SPECIALIST", "READ",
					"DENIED", "APPOINTMENT_ACTOR_MISMATCH", correlationId, clock.instant()));
			throw notFound();
		}
		var decision = transactions.execute(status -> specialistDecision(context, specialistId, correlationId));
		if (decision.error() != null) throw decision.error();
		return decision.view();
	}

	public AiDraftSource aiDraftSource(UUID userId, String bearerToken, UUID correlationId, UUID appointmentId,
			long expectedVersion, Runnable authorizeSource) {
		var context = appointments.get(appointmentId, bearerToken, correlationId);
		requireOwnerConfirmed(context, userId);
		authorizeSource.run();
		return transactions.execute(status -> {
			var brief = requiredBriefForUpdate(appointmentId, userId);
			requireVersion(brief.version(), expectedVersion);
			if (!brief.status().equals("DRAFT") || records.findActiveGrantForUpdate(brief.id()) != null) {
				throw new ApiException(HttpStatus.CONFLICT, "CONSULTATION_BRIEF_DRAFT_REQUIRED",
						"AI suggestions are available only for the current private draft");
			}
			return new AiDraftSource(brief.id(), brief.appointmentId(), brief.version(), brief.currentSituation(),
					brief.supportEvaluationId(), screening(userId, brief.supportEvaluationId()), brief.userGoals());
		});
	}

	private BriefView saveDraft(AppointmentContext context, UUID userId, UUID correlationId,
			Long expectedVersion, SaveDraftCommand command) {
		var screening = screening(userId, command.supportEvaluationId());
		var existing = records.findByAppointmentForUpdate(context.appointmentId());
		var now = clock.instant();
		if (existing == null) {
			if (expectedVersion != null) throw versionMismatch();
			var id = UUID.randomUUID();
			try { records.insertDraft(id, context, userId, command, now); }
			catch (DuplicateKeyException exception) { throw versionMismatch(); }
			audit(context.appointmentId(), null, userId, "USER", "DRAFT_SAVED", "ALLOWED", "DRAFT_CREATED",
					correlationId, now);
			return view(id, screening);
		}
		if (existing.status().equals("DELETED")) throw new ApiException(HttpStatus.CONFLICT,
				"CONSULTATION_BRIEF_DELETED", "Deleted consultation brief cannot be restored");
		if (existing.status().equals("APPROVED") && records.findActiveGrantForUpdate(existing.id()) != null) {
			throw new ApiException(HttpStatus.CONFLICT, "CONSULTATION_BRIEF_ACCESS_ACTIVE",
					"Revoke specialist access before editing the approved brief");
		}
		requireVersion(existing.version(), expectedVersion);
		var changed = records.updateDraft(existing.id(), existing.version(), context, command, now);
		if (changed != 1) throw versionMismatch();
		audit(context.appointmentId(), null, userId, "USER", "DRAFT_SAVED", "ALLOWED", "DRAFT_UPDATED",
				correlationId, now);
		return view(existing.id(), screening);
	}

	private BriefView approve(AppointmentContext context, UUID userId, UUID correlationId, long expectedVersion) {
		var brief = requiredBriefForUpdate(context.appointmentId(), userId);
		if (brief.status().equals("DELETED")) throw notFound();
		requireVersion(brief.version(), expectedVersion);
		if (!brief.status().equals("DRAFT")) throw new ApiException(HttpStatus.CONFLICT,
				"CONSULTATION_BRIEF_DRAFT_REQUIRED", "Only the current saved draft can be approved");
		var screening = screening(userId, brief.supportEvaluationId());
		var now = clock.instant();
		var oldGrant = records.findActiveGrantForUpdate(brief.id());
		if (oldGrant != null) records.revokeGrant(oldGrant.id(), now);
		var nextVersion = brief.version() + 1;
		var snapshotId = UUID.randomUUID();
		records.insertSnapshot(snapshotId, brief, nextVersion, context, userId, screening, now);
		var grantId = UUID.randomUUID();
		// Owner 2026-12-20: the specialist can read the approved brief as soon as the user approves it.
		records.insertGrant(grantId, brief.id(), snapshotId, context, userId, now,
				context.scheduledStartAt().plus(24, ChronoUnit.HOURS), now);
		records.markApproved(brief.id(), brief.version(), nextVersion, context, now);
		audit(context.appointmentId(), grantId, userId, "USER", "APPROVED", "ALLOWED",
				"EXACT_SNAPSHOT_APPROVED", correlationId, now);
		return view(brief.id(), screening);
	}

	private BriefView revoke(AppointmentContext context, UUID userId, UUID correlationId, long expectedVersion) {
		var brief = requiredBriefForUpdate(context.appointmentId(), userId);
		requireVersion(brief.version(), expectedVersion);
		var grant = records.findActiveGrantForUpdate(brief.id());
		if (grant == null) throw new ApiException(HttpStatus.CONFLICT, "CONSULTATION_BRIEF_ACCESS_NOT_ACTIVE",
				"Specialist access is not active");
		var now = clock.instant();
		records.revokeGrant(grant.id(), now);
		records.bumpVersion(brief.id(), brief.version(), now);
		audit(context.appointmentId(), grant.id(), userId, "USER", "REVOKED", "ALLOWED", "USER_REVOKED",
				correlationId, now);
		return view(brief.id(), screening(userId, brief.supportEvaluationId()));
	}

	private void delete(AppointmentContext context, UUID userId, UUID correlationId, long expectedVersion) {
		var brief = requiredBriefForUpdate(context.appointmentId(), userId);
		requireVersion(brief.version(), expectedVersion);
		var now = clock.instant();
		var grant = records.findActiveGrantForUpdate(brief.id());
		if (grant != null) records.revokeGrant(grant.id(), now);
		records.markDeleted(brief.id(), brief.version(), now);
		records.clearSnapshots(brief.id(), now);
		aiDrafts.failForDeletedBrief(brief.id(), now);
		audit(context.appointmentId(), grant == null ? null : grant.id(), userId, "USER", "DELETED", "ALLOWED",
				"USER_DELETED", correlationId, now);
	}

	private ReadDecision specialistDecision(AppointmentContext context, UUID specialistId, UUID correlationId) {
		var now = clock.instant();
		if (!List.of("CONFIRMED", "IN_PROGRESS").contains(context.status())) {
			audit(context.appointmentId(), null, specialistId, "SPECIALIST", "READ", "DENIED",
					"APPOINTMENT_NOT_ACTIVE", correlationId, now);
			return denied(HttpStatus.FORBIDDEN, "CONSULTATION_BRIEF_APPOINTMENT_NOT_ACTIVE",
					"The appointment is not active");
		}
		var grant = records.findLatestGrantForAppointmentForUpdate(context.appointmentId(), specialistId);
		if (grant == null || !grant.status().equals("ACTIVE")) {
			audit(context.appointmentId(), grant == null ? null : grant.id(), specialistId, "SPECIALIST", "READ",
					"DENIED", "ACCESS_REVOKED_OR_MISSING", correlationId, now);
			return denied(HttpStatus.FORBIDDEN, "CONSULTATION_BRIEF_ACCESS_DENIED",
					"Consultation brief access is unavailable");
		}
		if (!records.matchesApprovedAppointment(grant.id(), context)) {
			audit(context.appointmentId(), grant.id(), specialistId, "SPECIALIST", "READ", "DENIED",
					"APPOINTMENT_CHANGED", correlationId, now);
			return denied(HttpStatus.FORBIDDEN, "CONSULTATION_BRIEF_APPOINTMENT_CHANGED",
					"The appointment changed after this consultation brief was approved");
		}
		if (now.isBefore(grant.accessStartAt())) {
			audit(context.appointmentId(), grant.id(), specialistId, "SPECIALIST", "READ", "DENIED",
					"ACCESS_WINDOW_NOT_STARTED", correlationId, now);
			return denied(HttpStatus.FORBIDDEN, "CONSULTATION_BRIEF_ACCESS_TOO_EARLY",
					"Consultation brief access has not started");
		}
		if (now.isAfter(grant.accessEndAt())) {
			audit(context.appointmentId(), grant.id(), specialistId, "SPECIALIST", "READ", "DENIED",
					"ACCESS_WINDOW_EXPIRED", correlationId, now);
			return denied(HttpStatus.FORBIDDEN, "CONSULTATION_BRIEF_ACCESS_EXPIRED",
					"Consultation brief access has expired");
		}
		var view = snapshot(grant);
		if (view == null) {
			audit(context.appointmentId(), grant.id(), specialistId, "SPECIALIST", "READ", "DENIED",
					"SNAPSHOT_OR_SOURCE_MISSING", correlationId, now);
			return denied(HttpStatus.GONE, "CONSULTATION_BRIEF_UNAVAILABLE",
					"The approved consultation brief is unavailable");
		}
		audit(context.appointmentId(), grant.id(), specialistId, "SPECIALIST", "READ", "ALLOWED",
				"APPROVED_SNAPSHOT_READ", correlationId, now);
		return new ReadDecision(view, null);
	}

	private BriefView ownView(UUID appointmentId, UUID userId) {
		var brief = records.findLiveId(appointmentId, userId).orElseThrow(this::notFound);
		return view(brief, null);
	}

	private BriefView view(UUID briefId, List<ScreeningContext> knownScreening) {
		var brief = records.findLive(briefId);
		var grant = records.findLatestGrant(briefId);
		var screening = knownScreening == null ? screeningForView(brief, grant) : knownScreening;
		return new BriefView(brief.id(), brief.appointmentId(), brief.status(), brief.currentSituation(),
				brief.supportEvaluationId(), screening, brief.userGoals(), grant == null ? null : grant.snapshotId(),
				grant == null ? "NONE" : grant.status(), grant == null ? null : grant.accessStartAt(),
				grant == null ? null : grant.accessEndAt(), brief.version(), brief.updatedAt());
	}

	private List<ScreeningContext> screeningForView(BriefRow brief, GrantRow grant) {
		if (brief.status().equals("APPROVED") && grant != null) {
			var stored = records.findSnapshotScreening(grant.snapshotId());
			if (stored.isPresent()) return stored.get();
		}
		return screening(records.findUserId(brief.id()), brief.supportEvaluationId());
	}

	private SpecialistBriefView snapshot(GrantRow grant) {
		return records.findLiveSnapshot(grant)
				.filter(snapshot -> supportEvaluations.screeningContext(snapshot.userId(),
						snapshot.view().supportEvaluationId()).size() == 2)
				.map(SnapshotRow::view).orElse(null);
	}

	private List<ScreeningContext> screening(UUID userId, UUID evaluationId) {
		var rows = supportEvaluations.screeningContext(userId, evaluationId).stream()
				.map(row -> new ScreeningContext(row.instrument(), row.domain(), row.screeningLevel(),
						row.questionnaireVersion(), row.scoringVersion(), row.evaluatedAt(), row.policyVersion()))
				.toList();
		if (rows.size() != 2) throw new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_EVALUATION_NOT_FOUND",
				"The selected screening context was not found");
		return rows;
	}

	private BriefRow requiredBriefForUpdate(UUID appointmentId, UUID userId) {
		var brief = records.findByAppointmentForUpdate(appointmentId);
		if (brief == null || !records.findUserId(brief.id()).equals(userId) || brief.status().equals("DELETED")) throw notFound();
		return brief;
	}

	private void audit(UUID appointmentId, UUID grantId, UUID actorId, String actorType, String action,
			String outcome, String reason, UUID correlationId, Instant now) {
		records.insertAudit(appointmentId, grantId, actorId, actorType, action, outcome, reason, correlationId, now);
	}

	private void requireOwnerConfirmed(AppointmentContext context, UUID userId) {
		if (!context.userAccountId().equals(userId)) throw notFound();
		// Owner 2026-12-20: preparation stays open after the start time while the appointment is active.
		if (!List.of("CONFIRMED", "IN_PROGRESS").contains(context.status())) throw new ApiException(
				HttpStatus.CONFLICT, "CONSULTATION_BRIEF_APPOINTMENT_NOT_CONFIRMED", "A confirmed appointment is required");
	}

	private void requireVersion(long actual, Long expected) {
		if (expected == null) throw new ApiException(HttpStatus.PRECONDITION_REQUIRED,
				"CONSULTATION_BRIEF_VERSION_REQUIRED", "If-Match must contain the current consultation brief version");
		if (actual != expected) throw versionMismatch();
	}

	private ApiException versionMismatch() {
		return new ApiException(HttpStatus.PRECONDITION_FAILED, "CONSULTATION_BRIEF_VERSION_MISMATCH",
				"The consultation brief changed; reload before retrying");
	}

	private ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "CONSULTATION_BRIEF_NOT_FOUND",
				"The consultation brief was not found");
	}

	private ReadDecision denied(HttpStatus status, String code, String message) {
		return new ReadDecision(null, new ApiException(status, code, message));
	}

	public record SaveDraftCommand(String currentSituation, UUID supportEvaluationId, List<String> userGoals) { }
	public record ScreeningContext(String instrument, String domain, String screeningLevel,
			String questionnaireVersion, String scoringVersion, Instant evaluatedAt, String policyVersion) { }
	public record BriefView(UUID id, UUID appointmentId, String status, String currentSituation,
			UUID supportEvaluationId, List<ScreeningContext> screeningContext, List<String> userGoals,
			UUID approvedSnapshotId, String sharingStatus, Instant accessStartAt, Instant accessEndAt,
			long version, Instant updatedAt) { }
	public record SpecialistBriefView(UUID snapshotId, UUID appointmentId, String currentSituation,
			UUID supportEvaluationId, List<ScreeningContext> screeningContext, List<String> userGoals,
			long snapshotVersion, Instant approvedAt, Instant accessStartAt, Instant accessEndAt,
			String sourceType) { }
	public record ScreeningContextChoice(UUID supportEvaluationId, Instant evaluatedAt,
			List<ScreeningContext> screeningContext) { }
	public record ScreeningContextList(List<ScreeningContextChoice> items, int count) { }
	public record AiDraftSource(UUID briefId, UUID appointmentId, long briefVersion, String currentSituation,
			UUID supportEvaluationId, List<ScreeningContext> screeningContext, List<String> userGoals) { }

	private record ReadDecision(SpecialistBriefView view, ApiException error) { }
}
