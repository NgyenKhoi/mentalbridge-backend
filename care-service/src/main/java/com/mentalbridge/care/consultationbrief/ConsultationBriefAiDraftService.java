package com.mentalbridge.care.consultationbrief;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionException;

import com.mentalbridge.care.consent.ConsentService;
import com.mentalbridge.care.consultationbrief.ConsultationBriefAiDraftRepository.JobRow;
import com.mentalbridge.care.consultationbrief.ConsultationBriefService.AiDraftSource;
import com.mentalbridge.care.shared.ApiException;

@Service
public class ConsultationBriefAiDraftService {

	public static final String SOURCE_SET_VERSION = "consultation-brief-ai-source-v1";
	private static final Duration STALLED_AFTER = Duration.ofMinutes(5);
	private final ConsultationBriefService briefs;
	private final ConsentService consents;
	private final ConsultationBriefAiDraftWorker worker;
	private final ConsultationBriefAiDraftRepository jobs;
	private final TransactionTemplate transactions;
	private final Clock clock;

	public ConsultationBriefAiDraftService(ConsultationBriefService briefs, ConsentService consents,
			ConsultationBriefAiDraftWorker worker, ConsultationBriefAiDraftRepository jobs,
			TransactionTemplate transactions, Clock clock) {
		this.briefs = briefs;
		this.consents = consents;
		this.worker = worker;
		this.jobs = jobs;
		this.transactions = transactions;
		this.clock = clock;
	}

	public JobView create(UUID userId, String bearerToken, UUID correlationId, UUID appointmentId,
			long expectedVersion, String idempotencyKey) {
		if (idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9._:-]{8,128}")) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_INVALID",
					"Idempotency-Key must contain 8 to 128 safe characters");
		}
		requireAiContextConsent(userId);
		var source = briefs.aiDraftSource(userId, bearerToken, correlationId, appointmentId, expectedVersion,
				() -> requireAiContextConsent(userId));
		var fingerprint = fingerprint(source);
		var existing = jobs.findByKey(userId, idempotencyKey);
		if (existing != null) return replay(existing, fingerprint);
		var jobId = UUID.randomUUID();
		var now = clock.instant();
		try { transactions.executeWithoutResult(status -> jobs.insertRunning(jobId, appointmentId, source, userId,
				idempotencyKey, fingerprint, now)); }
		catch (DuplicateKeyException exception) {
			var stored = jobs.findByKey(userId, idempotencyKey);
			if (stored == null) throw exception;
			return replay(stored, fingerprint);
		}
		worker.dispatch(jobId, userId, source, bearerToken, correlationId);
		return view(jobId);
	}

	private JobView replay(JobRow existing, String fingerprint) {
		if (!existing.requestFingerprint().equals(fingerprint)) {
			throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
					"Idempotency-Key was reused for a different consultation brief version");
		}
		return view(existing.id());
	}

	private void requireAiContextConsent(UUID userId) {
		ConsentService.AiAuthorizationView authorization;
		try { authorization = consents.authorizeAiContextProcessing(userId); }
		catch (DataAccessException | TransactionException exception) {
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "CONSENT_UNAVAILABLE",
					"Current consent authority is unavailable");
		}
		if (!authorization.authorized()) {
			throw new ApiException(HttpStatus.CONFLICT, "AI_CONTEXT_CONSENT_REQUIRED",
					"Current AI context processing consent is required");
		}
	}

	public JobView get(UUID userId, UUID appointmentId, UUID jobId) {
		var owner = jobs.findOwner(jobId, appointmentId);
		if (owner.isEmpty() || !owner.orElseThrow().equals(userId)) throw notFound();
		return view(jobId);
	}

	private JobView view(UUID id) {
		var now = clock.instant();
		jobs.failIfStalled(id, now, now.minus(STALLED_AFTER));
		return jobs.find(id);
	}

	private String fingerprint(AiDraftSource source) {
		try {
			var value = source.appointmentId() + "|" + source.briefId() + "|" + source.briefVersion()
					+ "|" + source.supportEvaluationId() + "|" + SOURCE_SET_VERSION;
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
					.digest(value.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}

	private ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "CONSULTATION_BRIEF_AI_DRAFT_NOT_FOUND",
				"The AI consultation brief draft job was not found");
	}

	public record JobView(UUID jobId, UUID appointmentId, UUID consultationBriefId, long consultationBriefVersion,
			UUID supportEvaluationId, String sourceSetVersion, String status, int attemptCount, String terminalReason,
			String currentSituation, List<String> userGoals, String consentPolicyVersion, String servicePlan,
			String entitlementSource, String entitlementPolicyVersion, Long entitlementVersion,
			String routingPolicyVersion, String providerApprovalVersion, String provider, String model,
			String promptVersion, Integer schemaVersion, Instant createdAt, Instant updatedAt, Instant completedAt) { }
}
