package com.mentalbridge.consultation.summary;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.shared.ApiException;
import com.mentalbridge.consultation.summary.SessionSummaryRepository.PreviousSummary;

@Service
public class SessionSummaryService {

	private static final String SCHEMA_VERSION = "session-summary-v1";
	private static final Duration BRIEF_ACCESS_WINDOW = Duration.ofHours(24);
	private final SessionSummaryRepository summaries;
	private final ObjectMapper json;
	private final Clock clock;

	SessionSummaryService(SessionSummaryRepository summaries, ObjectMapper json, Clock clock) {
		this.summaries = summaries;
		this.json = json;
		this.clock = clock;
	}

	@Transactional
	public SessionSummaryResponse publish(UUID specialistId, UUID appointmentId, String idempotencyKey,
			Long expectedVersion, PublishSessionSummaryRequest request) {
		validateResourceSteps(request.agreedNextSteps());
		var requestHash = hash(request);
		var replay = summaries.findCommand(specialistId, idempotencyKey);
		if (replay.isPresent()) {
			if (!appointmentId.equals(replay.get().appointmentId())
					|| !MessageDigest.isEqual(replay.get().requestHash().getBytes(StandardCharsets.UTF_8),
					requestHash.getBytes(StandardCharsets.UTF_8))) {
				throw new ApiException(HttpStatus.CONFLICT, "SESSION_SUMMARY_IDEMPOTENCY_CONFLICT",
						"The idempotency key was already used for different summary content");
			}
			return readById(replay.get().id(), false);
		}

		var appointment = summaries.lockSpecialistAppointment(appointmentId, specialistId)
				.orElseThrow(() -> notFound());
		if (!"COMPLETED".equals(appointment.status()) || appointment.completionFactId() == null) {
			throw new ApiException(HttpStatus.CONFLICT, "SESSION_SUMMARY_REQUIRES_COMPLETED_APPOINTMENT",
					"A session summary can be published only after evidence-backed completion");
		}

		var previous = summaries.findLatest(appointmentId);
		if (previous.isPresent() && expectedVersion == null) {
			throw new ApiException(HttpStatus.PRECONDITION_REQUIRED, "SESSION_SUMMARY_VERSION_REQUIRED",
					"If-Match must contain the quoted current summary version for an amendment");
		}
		if (previous.isPresent() && expectedVersion.longValue() != previous.get().version()) {
			throw new ApiException(HttpStatus.PRECONDITION_FAILED, "SESSION_SUMMARY_VERSION_MISMATCH",
					"The session summary changed before this amendment was published");
		}
		if (previous.isEmpty() && expectedVersion != null) {
			throw new ApiException(HttpStatus.PRECONDITION_FAILED, "SESSION_SUMMARY_VERSION_MISMATCH",
					"No published session summary exists for the supplied version");
		}

		var summaryId = UUID.randomUUID();
		var version = previous.map(item -> item.version() + 1).orElse(1L);
		var now = clock.instant();
		summaries.insertSummary(summaryId, appointmentId, appointment.userId(), specialistId, version,
				SCHEMA_VERSION, writeJson(request.topicsDiscussed()), clean(request.progressSummary()),
				clean(request.specialistNoteForUser()), request.followUpSuggested(),
				previous.map(PreviousSummary::id).orElse(null), idempotencyKey, requestHash, now);
		for (int index = 0; index < request.agreedNextSteps().size(); index++) {
			var step = request.agreedNextSteps().get(index);
			summaries.insertNextStep(UUID.randomUUID(), summaryId, index, step.type().name(), step.title().trim(),
					clean(step.details()), step.resourceId(), clean(step.resourceVersion()),
					step.resourceProposalReasonCode() == null ? null : step.resourceProposalReasonCode().name(),
					appointment.userId(), now);
		}
		summaries.insertReuseConsent(summaryId, appointment.userId(), now);
		return readById(summaryId, false);
	}

	@Transactional(readOnly = true)
	public SessionSummaryResponse.ListResponse specialistHistory(UUID specialistId, UUID appointmentId) {
		requireAppointmentActor(appointmentId, specialistId, false);
		return history(appointmentId, false);
	}

	@Transactional(readOnly = true)
	public SessionSummaryResponse.ListResponse userHistory(UUID userId, UUID appointmentId) {
		requireAppointmentActor(appointmentId, userId, true);
		return history(appointmentId, true);
	}

	@Transactional
	public SessionSummaryResponse updateConsent(UUID userId, UUID summaryId, long expectedVersion,
			boolean approved) {
		var current = summaries.lockConsent(summaryId, userId).orElseThrow(() -> notFound());
		if (current.version() != expectedVersion) throw versionMismatch();
		if (current.approved() != approved) {
			summaries.updateConsent(summaryId, approved, clock.instant());
		}
		return readById(summaryId, true);
	}

	@Transactional
	public SessionSummaryResponse updateNextStep(UUID userId, UUID nextStepId, long expectedVersion,
			AgreedNextStepState state, boolean hidden) {
		var owner = summaries.lockStepOwner(nextStepId, userId).orElseThrow(() -> notFound());
		if (owner.version() != expectedVersion) throw versionMismatch();
		summaries.updateStepState(nextStepId, state.name(), hidden, clock.instant());
		return readById(owner.summaryId(), true);
	}

	@Transactional(readOnly = true)
	public SessionSummaryResponse reusable(UUID actorId, boolean user, boolean specialist,
			UUID targetAppointmentId, UUID summaryId, long version) {
		var target = summaries.findReuseTarget(targetAppointmentId, user, specialist, actorId)
				.orElseThrow(() -> notFound());
		if (!List.of("CONFIRMED", "IN_PROGRESS").contains(target.status())) throw reuseNotEligible();
		var now = clock.instant();
		if (user && !now.isBefore(target.scheduledStartAt())) throw reuseNotEligible();
		if (specialist && (now.isBefore(target.scheduledStartAt().minus(BRIEF_ACCESS_WINDOW))
				|| now.isAfter(target.scheduledStartAt().plus(BRIEF_ACCESS_WINDOW)))) throw reuseNotEligible();

		var source = summaries.findReuseSource(summaryId).orElseThrow(() -> notFound());
		if (source.version() != version || !source.approved()) {
			throw new ApiException(HttpStatus.FORBIDDEN, "SESSION_SUMMARY_REUSE_NOT_APPROVED",
				"The exact session summary version is not approved for reuse");
		}
		if (!source.userId().equals(target.userId()) || source.appointmentId().equals(targetAppointmentId)
				|| !source.scheduledEndAt().isBefore(target.scheduledStartAt())) throw reuseNotEligible();
		return readById(summaryId, false);
	}

	/**
	 * Earlier summaries the user approved for reuse, for the specialist of a later active appointment. Same
	 * eligibility as {@link #reusable}; only the latest version of each earlier session counts, because consent
	 * is per exact version and an unapproved amendment supersedes an approved older version.
	 */
	@Transactional(readOnly = true)
	public SessionSummaryResponse.ReusableListResponse specialistReusable(UUID specialistId, UUID targetAppointmentId) {
		var target = summaries.findSpecialistReuseTarget(targetAppointmentId, specialistId)
				.orElseThrow(() -> notFound());
		var now = clock.instant();
		if (!List.of("CONFIRMED", "IN_PROGRESS").contains(target.status())
				|| now.isBefore(target.scheduledStartAt().minus(BRIEF_ACCESS_WINDOW))
				|| now.isAfter(target.scheduledStartAt().plus(BRIEF_ACCESS_WINDOW))) throw reuseNotEligible();

		var items = summaries.findReusable(target.userId(), targetAppointmentId, target.scheduledStartAt()).stream()
				.map(row -> new SessionSummaryResponse.ReusableItem(readById(row.summaryId(), false),
						row.sessionStartedAt(), row.specialistDisplayName(), specialistId.equals(row.specialistId())))
				.toList();
		return new SessionSummaryResponse.ReusableListResponse(items, items.size(), now);
	}

	@Transactional(readOnly = true)
	public ResourceProposalResponse resourceProposal(UUID actorId, UUID proposalId) {
		var proposal = summaries.findProposal(proposalId, actorId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
						"RESOURCE_PROPOSAL_NOT_FOUND", "The resource proposal was not found"));
		if (!"COMPLETED".equals(proposal.appointmentStatus()) || proposal.completionFactId() == null
				|| proposal.summaryVersion() != proposal.latestSummaryVersion()
				|| "SKIPPED".equals(proposal.state()) || proposal.hidden()) {
			throw new ApiException(HttpStatus.CONFLICT, "RESOURCE_PROPOSAL_STALE",
					"The resource proposal is no longer eligible for review");
		}
		return new ResourceProposalResponse(proposal.id(), proposal.summaryVersion(), proposal.appointmentId(),
				proposal.userId(), proposal.specialistId(), proposal.summaryId(), proposal.summaryVersion(),
				proposal.completionFactId(), proposal.resourceId(), proposal.resourceVersion(),
				ResourceProposalReasonCode.valueOf(proposal.reasonCode()), proposal.title(), proposal.details(),
				proposal.schemaVersion(), proposal.proposedAt());
	}

	private SessionSummaryResponse.ListResponse history(UUID appointmentId, boolean includeUserState) {
		var items = summaries.findIdsByAppointment(appointmentId).stream()
				.map(id -> readById(id, includeUserState)).toList();
		return new SessionSummaryResponse.ListResponse(items, items.size(), clock.instant());
	}

	private SessionSummaryResponse readById(UUID id, boolean includeUserState) {
		var summary = summaries.findSummary(id);
		var steps = summaries.findSteps(id, includeUserState);
		return new SessionSummaryResponse(summary.id(), summary.appointmentId(), summary.userId(), summary.specialistId(),
				summary.version(), summary.schemaVersion(), readTopics(summary.topicsJson()), summary.progressSummary(),
				summary.noteForUser(), summary.followUpSuggested(), summary.amendsId(), summary.publishedAt(),
				includeUserState ? summary.consent() : null, steps);
	}

	private void requireAppointmentActor(UUID appointmentId, UUID actorId, boolean user) {
		if (summaries.countAppointmentActor(appointmentId, actorId, user) != 1) throw notFound();
	}

	private void validateResourceSteps(List<PublishSessionSummaryRequest.NextStep> steps) {
		for (var step : steps) {
			var resource = step.type() == AgreedNextStepType.PLATFORM_RESOURCE;
			var hasProposal = step.resourceId() != null && clean(step.resourceVersion()) != null
					&& step.resourceProposalReasonCode() != null;
			var hasAnyProposalField = step.resourceId() != null || clean(step.resourceVersion()) != null
					|| step.resourceProposalReasonCode() != null;
			if ((resource && !hasProposal) || (!resource && hasAnyProposalField)) {
				throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AGREED_NEXT_STEP",
						"Platform resources require an exact resource id, version, and reason; other steps must omit them");
			}
		}
	}

	private String hash(PublishSessionSummaryRequest request) {
		try {
			var digest = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(digest.digest(writeJson(request).getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private String writeJson(Object value) {
		try { return json.writeValueAsString(value); }
		catch (JsonProcessingException exception) { throw new IllegalStateException(exception); }
	}

	private List<String> readTopics(String value) {
		try { return json.readValue(value, new TypeReference<>() { }); }
		catch (JsonProcessingException exception) { throw new IllegalStateException(exception); }
	}

	private String clean(String value) {
		if (value == null || value.isBlank()) return null;
		return value.trim();
	}

	private ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "SESSION_SUMMARY_NOT_FOUND", "The session summary was not found");
	}

	private ApiException versionMismatch() {
		return new ApiException(HttpStatus.PRECONDITION_FAILED, "SESSION_SUMMARY_VERSION_MISMATCH",
				"The session summary state changed before this command was applied");
	}

	private ApiException reuseNotEligible() {
		return new ApiException(HttpStatus.FORBIDDEN, "SESSION_SUMMARY_REUSE_NOT_ELIGIBLE",
				"The session summary is not eligible for this later appointment");
	}

}
