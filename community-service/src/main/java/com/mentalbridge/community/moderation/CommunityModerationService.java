package com.mentalbridge.community.moderation;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.mentalbridge.community.feed.CommunityChatProfiles;
import com.mentalbridge.community.feed.CommunityPostService;
import com.mentalbridge.community.moderation.CommunityModerationModels.Action;
import com.mentalbridge.community.moderation.CommunityModerationModels.CaseState;
import com.mentalbridge.community.moderation.CommunityModerationModels.CommunityOperationsSummary;
import com.mentalbridge.community.moderation.CommunityModerationModels.CreateModerationActionRequest;
import com.mentalbridge.community.moderation.CommunityModerationModels.CreateReportRequest;
import com.mentalbridge.community.moderation.CommunityModerationModels.Evidence;
import com.mentalbridge.community.moderation.CommunityModerationModels.ModerationCase;
import com.mentalbridge.community.moderation.CommunityModerationModels.Priority;
import com.mentalbridge.community.moderation.CommunityModerationModels.ReportReason;
import com.mentalbridge.community.moderation.CommunityModerationModels.TargetType;
import com.mentalbridge.community.notification.CommunityInteractionEventPublisher;
import com.mentalbridge.community.notification.CommunityInteractionFact;
import com.mentalbridge.community.notification.CommunityInteractionFact.InteractionKind;
import com.mentalbridge.community.shared.CommunityApiException;

@Service
class CommunityModerationService {

	private static final int MAX_DETAILS_CODE_POINTS = 1000;
	private static final String[] REPORT_REASONS = { "HARASSMENT", "PRIVACY_OR_DOXXING",
			"MEDICAL_MISINFORMATION", "SELF_HARM_OR_CRISIS_CONCERN", "SPAM",
			"SEXUAL_OR_VIOLENT_CONTENT", "OTHER" };

	private final CommunityModerationRepository repository;
	private final Clock clock;
	private final ObjectMapper objectMapper;
	private final com.mentalbridge.community.chat.CommunityChatVisibility chatVisibility;
	private final CommunityInteractionEventPublisher interactionEvents;
	private final CommunityChatProfiles profiles;
	private final CommunityPostService posts;

	@Autowired
	public CommunityModerationService(CommunityModerationRepository repository, Clock clock, ObjectMapper objectMapper,
			com.mentalbridge.community.chat.CommunityChatVisibility chatVisibility,
			CommunityInteractionEventPublisher interactionEvents, CommunityChatProfiles profiles,
			CommunityPostService posts) {
		this.repository = repository;
		this.clock = clock;
		this.objectMapper = objectMapper;
		this.chatVisibility = chatVisibility;
		this.interactionEvents = interactionEvents;
		this.profiles = profiles;
		this.posts = posts;
	}

	@Transactional
	void report(UUID subject, String idempotencyKey, CreateReportRequest request) {
		validateKey(idempotencyKey);
		if (request == null || request.targetType() == null || request.targetId() == null || request.reason() == null) {
			throw invalid("Report target and reason are required");
		}
		var details = normalizeDetails(request.details());
		var fingerprint = fingerprint(request.targetType().name(), request.targetId().toString(),
				request.reason().name(), details == null ? "" : details);
		var reporterId = ensureProfile(subject);
		var replay = repository.findReportFingerprint(reporterId, idempotencyKey);
		if (replay.isPresent()) {
			if (!replay.orElseThrow().equals(fingerprint)) throw CommunityApiException.idempotencyKeyReused();
			return;
		}
		var snapshot = visibleSnapshot(request.targetType(), request.targetId(), reporterId);
		var now = clock.instant();
		var caseId = repository.findCaseId(request.targetType(), request.targetId())
				.orElseGet(() -> createCase(request, snapshot, now));
		final int inserted;
		var reportId = UUID.randomUUID();
		try {
			inserted = repository.insertReport(reportId, reporterId, request.targetType(), request.targetId(),
					request.reason(), details, idempotencyKey, fingerprint, now);
		}
		catch (DataIntegrityViolationException exception) {
			throw CommunityApiException.idempotencyKeyReused();
		}
		if (inserted == 1) {
			repository.reopenResolvedCase(caseId, now);
			if (request.reason() == ReportReason.SELF_HARM_OR_CRISIS_CONCERN) {
				repository.raiseCasePriority(caseId, now);
			}
			interactionEvents.publish("REPORT_RECEIVED:" + reportId, CommunityInteractionFact.reportNotice(subject,
					factTarget(request.targetType()), request.targetId(), InteractionKind.REPORT_RECEIVED,
					postIdOf(request.targetType(), request.targetId()), now));
		}
	}

	@Transactional
	void hide(UUID subject, TargetType type, UUID targetId) {
		var profileId = ensureProfile(subject);
		visibleSnapshot(type, targetId, profileId);
		repository.insertHide(profileId, type, targetId, clock.instant());
	}

	@Transactional
	void unhide(UUID subject, TargetType type, UUID targetId) {
		var profileId = ensureProfile(subject);
		repository.deleteHide(profileId, type, targetId);
	}

	@Transactional
	void block(UUID subject, UUID blockedProfileId) {
		var blockerId = ensureProfile(subject);
		if (blockerId.equals(blockedProfileId) || !activeProfileExists(blockedProfileId)) throw CommunityApiException.profileNotFound();
		chatVisibility.changeBlock(blockerId, blockedProfileId, true, UUID.randomUUID());
	}

	@Transactional
	void unblock(UUID subject, UUID blockedProfileId) {
		var blockerId = ensureProfile(subject);
		if (!activeProfileExists(blockedProfileId)) throw CommunityApiException.profileNotFound();
		chatVisibility.changeBlock(blockerId, blockedProfileId, false, UUID.randomUUID());
	}

	@Transactional(readOnly = true)
	List<ModerationCase> list(CaseState state, TargetType targetType, Priority priority) {
		return repository.findCaseIds(state, targetType, priority).stream().map(this::get).toList();
	}

	@Transactional(readOnly = true)
	CommunityOperationsSummary operationsSummary() {
		var openCount = repository.countOpenCases();
		var totalCount = repository.countCases();
		return new CommunityOperationsSummary("COMMUNITY", clock.instant(), openCount, totalCount);
	}

	@Transactional(readOnly = true)
	ModerationCase get(UUID caseId) {
		var row = repository.findCase(caseId).orElseThrow(CommunityModerationService::caseNotFound);
		var reasons = repository.findReportReasons(row.targetType(), row.targetId())
				.stream().map(ReportReason::valueOf).toList();
		var contexts = repository.findReportContexts(row.targetType(), row.targetId());
		var actions = repository.findActions(caseId);
		return new ModerationCase(row.id(), row.targetType(), row.targetId(), row.state(), row.priority(), reasons, contexts,
				new Evidence(row.evidenceContent(), row.evidenceState(), row.evidenceVersion(),
						row.targetType() == TargetType.POST ? posts.readyMedia(row.targetId()) : List.of()), actions,
				row.createdAt(), row.updatedAt(), row.version());
	}

	ModerationCase act(UUID actorSubject, UUID caseId, String idempotencyKey, CreateModerationActionRequest request) {
		return act(actorSubject, caseId, idempotencyKey, request, null);
	}

	@Transactional
	ModerationCase act(UUID actorSubject, UUID caseId, String idempotencyKey, CreateModerationActionRequest request, UUID correlationId) {
		validateKey(idempotencyKey);
		if (request == null || request.action() == null || request.reasonCode() == null
				|| !request.reasonCode().matches("[A-Z0-9_]{1,64}")) throw invalid("Moderation action is invalid");
		var fingerprint = fingerprint(caseId.toString(), request.action().name(), request.reasonCode());
		var replay = repository.findActionReplay(actorSubject, idempotencyKey);
		if (replay.isPresent()) {
			var value = replay.orElseThrow();
			if (!value.fingerprint().equals(fingerprint) || !value.caseId().equals(caseId)) throw CommunityApiException.idempotencyKeyReused();
			return get(caseId);
		}
		var target = repository.lockCaseTarget(caseId).orElseThrow(CommunityModerationService::caseNotFound);
		var prior = currentTarget(target);
		var outcome = applyAction(actorSubject, caseId, target, prior, request);
		var now = clock.instant();
		var actionId = UUID.randomUUID();
		repository.insertAction(actionId, caseId, actorSubject, request.action(), request.reasonCode(),
				outcome.priorState(), outcome.resultingState(), outcome.target().version(), idempotencyKey, fingerprint, now);
		repository.resolveCase(caseId, now);
		notifyReporters(target, request.action(), now);
		if (request.action() == Action.REMOVE && target.type() == TargetType.POST
				&& List.of("ACTIVE", "MODERATION_HIDDEN").contains(outcome.priorState())) {
			authorAccountSubject(target).ifPresent(author -> interactionEvents.publish(
					"MODERATION_REMOVED:" + target.id() + ":" + outcome.target().version(),
					CommunityInteractionFact.postRemoved(author, target.id(), now)));
		}

		if (correlationId != null) {
			String eventType;
			String actionName;

			if (request.action() == Action.REMOVE && target.type() == TargetType.POST) {
				eventType = "community.post.removed";
				actionName = "COMMUNITY_POST_REMOVED";
			} else if (request.action() == Action.RESTRICT_COMMUNITY_ACCESS) {
				eventType = "community.user.suspended";
				actionName = "COMMUNITY_USER_SUSPENDED";
			} else if (request.action() == Action.NO_ACTION) {
				eventType = "community.moderation.case-resolved";
				actionName = "MODERATION_CASE_RESOLVED";
			} else {
				eventType = "community.moderation.action-applied";
				actionName = "MODERATION_ACTION_APPLIED";
			}

			UUID authorAccountSubject = authorAccountSubject(target).orElse(null);

			UUID targetAccountId = authorAccountSubject;
			String targetIdentifier = authorAccountSubject != null ? ("account:" + authorAccountSubject) : null;

			var auditEvent = new CommunityAdminAuditEvent(
					UUID.randomUUID(),
					eventType,
					now,
					"community-service",
					"1.0",
					"COMMUNITY",
					"COMMUNITY_MODERATION",
					actorSubject,
					"ADMIN",
					actionName,
					"SUCCEEDED",
					request.reasonCode(),
					correlationId,
					targetAccountId,
					targetIdentifier
			);

			try {
				String payloadJson = objectMapper.writeValueAsString(auditEvent);
				repository.insertAuditOutbox(auditEvent.eventId(), "audit:moderation:" + actionId,
						targetAccountId != null ? targetAccountId : caseId, payloadJson, now);
			}
			catch (Exception e) {
				throw new IllegalStateException("Failed to persist community admin audit outbox event", e);
			}
		}
		return get(caseId);
	}

	private void notifyReporters(Target target, Action action, Instant now) {
		var kind = switch (action) {
			case NO_ACTION -> InteractionKind.REPORT_DISMISSED;
			case HIDE, REMOVE, RESTRICT_COMMUNITY_ACCESS, APPLY_SENSITIVE_WARNING -> InteractionKind.REPORT_ACTIONED;
			default -> null;
		};
		if (kind == null) return;
		var postId = postIdOf(target.type(), target.id());
		repository.findActiveReporters(target.type(), target.id())
				.forEach(reporter -> interactionEvents.publish("REPORT_OUTCOME:" + reporter.reportId(),
						CommunityInteractionFact.reportNotice(reporter.subject(), factTarget(target.type()), target.id(),
								kind, postId, now)));
	}

	private UUID postIdOf(TargetType type, UUID targetId) {
		if (type == TargetType.POST) return targetId;
		return repository.findCommentPostId(targetId);
	}

	private static CommunityInteractionFact.TargetType factTarget(TargetType type) {
		return CommunityInteractionFact.TargetType.valueOf(type.name());
	}

	private java.util.Optional<UUID> authorAccountSubject(Target target) {
		if (target.authorId() == null) return java.util.Optional.empty();
		return repository.findAccountSubject(target.authorId());
	}

	@Transactional(readOnly = true)
	boolean isRestricted(UUID subject) {
		return repository.isRestricted(subject);
	}

	private UUID createCase(CreateReportRequest request, Snapshot snapshot, Instant now) {
		var id = UUID.randomUUID();
		repository.insertCaseIfAbsent(id, request.targetType(), request.targetId(),
				request.reason() == ReportReason.SELF_HARM_OR_CRISIS_CONCERN ? "HIGH" : "NORMAL", snapshot, now);
		return repository.getCaseId(request.targetType(), request.targetId());
	}

	private Snapshot visibleSnapshot(TargetType type, UUID targetId, UUID viewerId) {
		return repository.findVisibleSnapshot(type, targetId, viewerId)
				.orElseThrow(type == TargetType.POST ? CommunityApiException::postNotFound : CommunityApiException::commentNotFound);
	}

	private Snapshot currentTarget(Target target) {
		return repository.lockTargetSnapshot(target).orElseThrow(CommunityModerationService::caseNotFound);
	}

	private ActionOutcome applyAction(UUID actor, UUID caseId, Target target, Snapshot prior,
			CreateModerationActionRequest request) {
		if (request.action() == Action.NO_ACTION) return unchanged(prior, prior.state());
		if (request.action() == Action.APPLY_SENSITIVE_WARNING
				|| request.action() == Action.REMOVE_SENSITIVE_WARNING) {
			return applySensitiveWarning(target, prior, request.action());
		}
		if (request.action() == Action.RESTRICT_COMMUNITY_ACCESS) {
			chatVisibility.restrict(target.authorId(), UUID.randomUUID());
			repository.upsertAccessRestriction(target.authorId(), caseId, request.reasonCode(), actor, clock.instant());
			var resulting = new Snapshot(prior.content(), prior.state(), prior.version(), prior.authorId(), prior.warning());
			return new ActionOutcome(resulting, prior.state(), "COMMUNITY_ACCESS_RESTRICTED");
		}
		if (prior.state().equals("OWNER_DELETED") && request.action() != Action.RESTORE) {
			return unchanged(prior, prior.state());
		}
		var nextState = switch (request.action()) {
			case HIDE -> "MODERATION_HIDDEN";
			case REMOVE -> "MODERATION_REMOVED";
			case RESTORE -> "ACTIVE";
			default -> prior.state();
		};
		if (nextState.equals(prior.state())) return unchanged(prior, prior.state());
		if (request.action() == Action.RESTORE && !prior.state().startsWith("MODERATION_")) throw invalid("Only moderated content can be restored");
		if (target.type() == TargetType.COMMENT) {
			posts.moderateCommentState(target.id(), actor, prior.state(), nextState, prior.content(),
					prior.version() + 1, clock.instant());
		}
		else {
			posts.moderatePostState(target.id(), nextState, clock.instant());
		}
		var resulting = new Snapshot(prior.content(), nextState, prior.version() + 1, prior.authorId(), prior.warning());
		return new ActionOutcome(resulting, prior.state(), nextState);
	}

	private ActionOutcome applySensitiveWarning(Target target, Snapshot prior, Action action) {
		if (target.type() != TargetType.POST) {
			throw invalid("Sensitive-content warnings apply only to posts");
		}
		var desired = action == Action.APPLY_SENSITIVE_WARNING ? "SENSITIVE_CONTENT" : null;
		var priorWarning = warningState(prior.warning());
		var resultingWarning = warningState(desired);
		if (java.util.Objects.equals(prior.warning(), desired)) {
			return new ActionOutcome(prior, priorWarning, resultingWarning);
		}
		posts.changeSensitiveContentWarning(target.id(), desired, clock.instant());
		var resulting = new Snapshot(prior.content(), prior.state(), prior.version() + 1, prior.authorId(), desired);
		return new ActionOutcome(resulting, priorWarning, resultingWarning);
	}

	private ActionOutcome unchanged(Snapshot snapshot, String state) {
		return new ActionOutcome(snapshot, state, state);
	}

	private String warningState(String warning) {
		return warning == null ? "NONE" : warning;
	}

	private UUID ensureProfile(UUID subject) {
		var profile = profiles.ensure(subject);
		if (!profile.active()) throw CommunityApiException.communityAccessUnavailable();
		return profile.id();
	}

	private boolean activeProfileExists(UUID id) {
		return repository.activeProfileExists(id);
	}

	private String normalizeDetails(String value) {
		if (value == null) return null;
		var normalized = Normalizer.normalize(value.strip(), Normalizer.Form.NFC);
		if (normalized.isEmpty() || normalized.codePointCount(0, normalized.length()) > MAX_DETAILS_CODE_POINTS
				|| normalized.codePoints().anyMatch(codePoint -> Character.getType(codePoint) == Character.CONTROL)) {
			throw invalid("Report details must contain at most 1000 visible characters");
		}
		return normalized;
	}

	private void validateKey(String value) {
		if (value == null || value.length() < 16 || value.length() > 128 || !value.matches("[!-~]+")) {
			throw CommunityApiException.invalidIdempotencyKey();
		}
	}

	String fingerprint(String... values) {
		try {
			var digest = MessageDigest.getInstance("SHA-256");
			for (var value : values) {
				var bytes = value.getBytes(StandardCharsets.UTF_8);
				digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
				digest.update(bytes);
			}
			return HexFormat.of().formatHex(digest.digest());
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}

	private static CommunityApiException invalid(String message) {
		return new CommunityApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
	}

	private static CommunityApiException caseNotFound() {
		return new CommunityApiException(HttpStatus.NOT_FOUND, "COMMUNITY_MODERATION_CASE_NOT_FOUND", "Moderation case was not found");
	}

	record Snapshot(String content, String state, long version, UUID authorId, String warning) {
	}

	record ActionOutcome(Snapshot target, String priorState, String resultingState) {
	}

	record Target(TargetType type, UUID id, UUID authorId) {
	}

	record Reporter(UUID reportId, UUID subject) {
	}

	record Replay(String fingerprint, UUID caseId) {
	}

	record CaseRow(UUID id, TargetType targetType, UUID targetId, CaseState state, Priority priority,
			String evidenceContent, String evidenceState, long evidenceVersion, Instant createdAt, Instant updatedAt,
			long version) {
	}
}
