package com.mentalbridge.care.supportplan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;

import com.mentalbridge.care.shared.ApiException;

class SupportPlanControllerIfMatchTests {

	private final SupportPlanService plans = mock(SupportPlanService.class);
	private final SupportPlanController controller = new SupportPlanController(plans);

	@Test
	void overflowingIfMatchReturns400WithoutCallingService() {
		var jwt = Jwt.withTokenValue("test-token").header("alg", "RS256").subject(UUID.randomUUID().toString())
				.build();

		assertThatThrownBy(() -> controller.status(jwt, UUID.randomUUID(), "\"99999999999999999999\"",
				new SupportPlanController.ChangeStatusRequest("PAUSED", null)))
				.isInstanceOfSatisfying(ApiException.class, exception -> {
					assertThat(exception.status()).isEqualTo(HttpStatus.BAD_REQUEST);
					assertThat(exception.code()).isEqualTo("VALIDATION_FAILED");
				});
		verifyNoInteractions(plans);
	}
}
