package com.mentalbridge.care.consultationbrief;

import java.time.Clock;
import java.util.UUID;

import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.mentalbridge.care.consent.ConsentService;
import com.mentalbridge.care.consultationbrief.ConsultationBriefAiDraftClient.DraftProviderRequest;
import com.mentalbridge.care.consultationbrief.ConsultationBriefService.AiDraftSource;

import feign.FeignException;

@Component
public class ConsultationBriefAiDraftWorker {

	private final ConsultationBriefAiDraftClient client;
	private final ConsultationBriefAiDraftRepository jobs;
	private final ConsultationBriefRepository briefs;
	private final TransactionTemplate transactions;
	private final Clock clock;
	private final ConsentService consents;

	public ConsultationBriefAiDraftWorker(ConsultationBriefAiDraftClient client, ConsultationBriefAiDraftRepository jobs,
			ConsultationBriefRepository briefs, TransactionTemplate transactions, Clock clock, ConsentService consents) {
		this.client = client;
		this.jobs = jobs;
		this.briefs = briefs;
		this.transactions = transactions;
		this.clock = clock;
		this.consents = consents;
	}

	@Async
	public void dispatch(UUID jobId, UUID userId, AiDraftSource source, String bearerToken, UUID correlationId) {
		for (int attempt = 1; attempt <= 2; attempt++) {
			try {
				if (!consents.authorizeAiContextProcessing(userId).authorized()) {
					fail(jobId, "CONSENT_REQUIRED");
					return;
				}
				var request = new DraftProviderRequest(source.appointmentId(), source.briefId(), source.briefVersion(),
						source.supportEvaluationId(), source.currentSituation(), source.userGoals(), source.screeningContext(),
						ConsultationBriefAiDraftService.SOURCE_SET_VERSION);
				if (!markAttempt(jobId, attempt)) return;
				if (!consents.authorizeAiContextProcessing(userId).authorized()) {
					fail(jobId, "CONSENT_REQUIRED");
					return;
				}
				var result = client.draft(request, bearerToken, correlationId);
				complete(jobId, source, result);
				return;
			}
			catch (RuntimeException exception) {
				if (attempt < 2 && retryable(exception)) continue;
				fail(jobId, reason(exception));
				return;
			}
		}
	}

	private boolean markAttempt(UUID jobId, int attempt) {
		return jobs.markAttempt(jobId, attempt, clock.instant());
	}

	private void complete(UUID jobId, AiDraftSource source,
			ConsultationBriefAiDraftClient.DraftProviderResponse result) {
		transactions.executeWithoutResult(status -> {
			var current = briefs.findSourceStateForUpdate(source.briefId());
			if (current.isEmpty() || !current.orElseThrow().status().equals("DRAFT")
					|| current.orElseThrow().version() != source.briefVersion()) {
				fail(jobId, current.isPresent() && current.orElseThrow().status().equals("DELETED")
						? "SOURCE_DELETED" : "SOURCE_CHANGED");
				return;
			}
			var now = clock.instant();
			jobs.complete(jobId, result, now);
		});
	}

	private void fail(UUID jobId, String reason) {
		var now = clock.instant();
		jobs.failRunning(jobId, reason, now);
	}

	private boolean retryable(RuntimeException error) {
		return !(error instanceof FeignException exception) || exception.status() < 0 || exception.status() >= 500;
	}

	private String reason(RuntimeException error) {
		if (error instanceof ConsultationBriefAiDraftClient.InvalidDraftProviderResponseException) {
			return "INVALID_PROVIDER_RESULT";
		}
		if (error instanceof FeignException exception) {
			if (exception.status() == 403) return "CONSENT_REQUIRED";
			if (exception.status() == 401) return "AUTHORIZATION_REJECTED";
		}
		return "PROVIDER_UNAVAILABLE";
	}
}
