package com.mentalbridge.consultation.earnings;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AdminPayoutController {

	private final AdminPayoutQueries queries;
	private final PayoutTransactions transactions;
	private final PayoutRetryService retries;

	public AdminPayoutController(AdminPayoutQueries queries, PayoutTransactions transactions, PayoutRetryService retries) {
		this.queries = queries;
		this.transactions = transactions;
		this.retries = retries;
	}

	@GetMapping("/api/v1/admin/payouts")
	public AdminPayoutResponse payouts(
			@RequestParam(required = false) String status,
			@RequestParam(required = false) String from,
			@RequestParam(required = false) String to,
			@RequestParam(required = false) String toExclusive,
			@RequestParam(required = false) UUID specialistAccountId,
			@RequestParam(required = false) UUID payoutId,
			@RequestParam(required = false) String idempotencyKey,
			@RequestParam(required = false) String providerReference,
			@RequestParam(required = false, defaultValue = "0") Integer offset,
			@RequestParam(required = false, defaultValue = "200") Integer limit) {

		return queries.list(status, from, to, toExclusive, specialistAccountId, payoutId, idempotencyKey,
				providerReference, offset, limit);
	}

	@GetMapping("/api/v1/admin/payouts/{payoutId}")
	public AdminPayoutDetailResponse payoutDetail(@PathVariable UUID payoutId) {
		return queries.detail(payoutId);
	}

	@org.springframework.web.bind.annotation.PostMapping("/api/v1/admin/payouts/{payoutId}/retry")
	public org.springframework.http.ResponseEntity<AdminPayoutDetailResponse> retry(@org.springframework.security.core.annotation.AuthenticationPrincipal org.springframework.security.oauth2.jwt.Jwt jwt,
			@PathVariable UUID payoutId,
			@org.springframework.web.bind.annotation.RequestHeader(name="X-Correlation-Id",required=false) UUID correlationId,
			@org.springframework.web.bind.annotation.RequestHeader("Idempotency-Key") @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(min=16,max=128) String key,
			@jakarta.validation.Valid @org.springframework.web.bind.annotation.RequestBody RetryPayout request) {
		retries.retry(com.mentalbridge.consultation.shared.RequestIdentity.subject(jwt),payoutId,
				request.expectedAttemptId(),key,correlationId == null ? UUID.randomUUID() : correlationId);
		return org.springframework.http.ResponseEntity.ok().header("Cache-Control", "no-store").body(queries.detail(payoutId));
	}

	@org.springframework.web.bind.annotation.PostMapping("/api/v1/admin/payouts/{payoutId}/close-failed")
	public org.springframework.http.ResponseEntity<AdminPayoutDetailResponse> closeFailed(@org.springframework.security.core.annotation.AuthenticationPrincipal org.springframework.security.oauth2.jwt.Jwt jwt,
			@PathVariable UUID payoutId,
			@org.springframework.web.bind.annotation.RequestHeader(name="X-Correlation-Id",required=false) UUID correlationId,
			@org.springframework.web.bind.annotation.RequestHeader("Idempotency-Key") @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(min=16,max=128) String key,
			@jakarta.validation.Valid @org.springframework.web.bind.annotation.RequestBody CloseFailedPayout request) {
		transactions.closeFailed(com.mentalbridge.consultation.shared.RequestIdentity.subject(jwt),payoutId,
				request.expectedAttemptId(),key,correlationId == null ? UUID.randomUUID() : correlationId);
		return org.springframework.http.ResponseEntity.ok().header("Cache-Control", "no-store").body(queries.detail(payoutId));
	}

	public record CloseFailedPayout(@jakarta.validation.constraints.NotNull UUID expectedAttemptId,
			@jakarta.validation.constraints.NotNull @jakarta.validation.constraints.Pattern(regexp="DESTINATION_UNUSABLE") String reasonCode) {
		@com.fasterxml.jackson.annotation.JsonAnySetter
		public void rejectUnknownProperty(String name, Object value) {
			throw new IllegalArgumentException("Unsupported payout close field");
		}
	}

	public record RetryPayout(@jakarta.validation.constraints.NotNull UUID expectedAttemptId) {
		@com.fasterxml.jackson.annotation.JsonAnySetter
		public void rejectUnknownProperty(String name, Object value) {
			throw new IllegalArgumentException("Unsupported payout retry field");
		}
	}
}
