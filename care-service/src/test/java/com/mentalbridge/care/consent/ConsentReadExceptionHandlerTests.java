package com.mentalbridge.care.consent;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;

import com.mentalbridge.care.shared.ApiExceptionHandler;

class ConsentReadExceptionHandlerTests {
	@AfterEach void clearContext() { SecurityContextHolder.clearContext(); }

	@Test
	void unavailableConsentAuthorityKeeps503WhenTheGeneralHandlerIsRegisteredFirst() throws Exception {
		var owner = UUID.randomUUID();
		var consents = mock(ConsentService.class);
		when(consents.authorizeAiPurposes(owner)).thenThrow(new CannotCreateTransactionException("synthetic outage"));
		SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(
				Jwt.withTokenValue("synthetic").header("alg", "none").subject(owner.toString()).build()));
		var mvc = MockMvcBuilders.standaloneSetup(new ConsentController(consents))
				.setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
				.setControllerAdvice(new ApiExceptionHandler(), new ConsentReadExceptionHandler()).build();

		mvc.perform(get("/api/v1/consents/ai-authorizations")).andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.code").value("CONSENT_UNAVAILABLE"));
	}
}
