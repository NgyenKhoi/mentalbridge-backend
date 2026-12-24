package com.mentalbridge.care.support;

import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mentalbridge.care.shared.ApiException;

@RestController
public class CombinedScreeningMeaningController {

	private final CombinedScreeningMeaningService meanings;
	private final AnonymousCombinedMeaningService anonymousMeanings;

	public CombinedScreeningMeaningController(CombinedScreeningMeaningService meanings,
			AnonymousCombinedMeaningService anonymousMeanings) {
		this.anonymousMeanings = anonymousMeanings;
		this.meanings = meanings;
	}

	@GetMapping("/api/v1/support-evaluations/{supportEvaluationId}/combined-meaning")
	ResponseEntity<CombinedScreeningMeaningService.CombinedMeaningView> get(@AuthenticationPrincipal Jwt jwt,
			@PathVariable UUID supportEvaluationId) {
		return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(meanings.get(subject(jwt), supportEvaluationId));
	}

	@GetMapping("/api/v1/anonymous-assessment-sessions/{sessionId}/combined-meaning")
	ResponseEntity<AnonymousCombinedMeaningService.AnonymousCombinedMeaningView> getAnonymous(@PathVariable UUID sessionId,
			@RequestHeader("X-Anonymous-Session-Token") String sessionToken, @RequestParam UUID phq9AssessmentId,
			@RequestParam UUID gad7AssessmentId) {
		return ResponseEntity.ok().cacheControl(CacheControl.noStore())
				.body(anonymousMeanings.get(sessionId, sessionToken, phq9AssessmentId, gad7AssessmentId));
	}

	private UUID subject(Jwt jwt) {
		try {
			if (jwt.getSubject() == null) throw new IllegalArgumentException();
			return UUID.fromString(jwt.getSubject());
		}
		catch (IllegalArgumentException exception) {
			throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
					"Authenticated account identifier is invalid");
		}
	}
}
