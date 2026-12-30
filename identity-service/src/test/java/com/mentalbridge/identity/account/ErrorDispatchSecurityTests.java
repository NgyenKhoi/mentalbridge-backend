package com.mentalbridge.identity.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mentalbridge.identity.IdentityTestProperties;
import com.mentalbridge.identity.configuration.JwtProperties;
import com.mentalbridge.identity.configuration.SecurityConfiguration;
import com.mentalbridge.identity.shared.ApiExceptionHandler;
import com.mentalbridge.identity.shared.SecurityProblemSupport;

@SpringBootTest(classes = ErrorDispatchSecurityTests.TestApplication.class,
		webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ErrorDispatchSecurityTests extends IdentityTestProperties {

	@Value("${local.server.port}")
	private int port;

	@Value("${mentalbridge.identity.notification-service-token}")
	private String serviceToken;

	@MockitoBean
	private AccountQueryService accounts;

	@Test
	void unknownAccountReaches404WithAValidServiceToken() throws Exception {
		when(accounts.findVerifiedDeliveryEmail(any(), any())).thenReturn(Optional.empty());

		var response = get("/internal/v1/notification-delivery-contacts/" + UUID.randomUUID(), serviceToken);

		assertThat(response.statusCode()).isEqualTo(404);
	}

	@Test
	void unhandledFailureOnAPublicEndpointIsA500WithoutInternalDetail() throws Exception {
		var response = get("/api/v1/auth/refresh", null);

		assertThat(response.statusCode()).isEqualTo(500);
		assertThat(response.body()).doesNotContain("synthetic-internal-detail");
	}

	@Test
	void wrongServiceTokenStillReturns401() throws Exception {
		assertThat(get("/internal/v1/notification-delivery-contacts/" + UUID.randomUUID(), "wrong").statusCode())
				.isEqualTo(401);
	}

	@ParameterizedTest
	@ValueSource(strings = { "/api/v1/account", "/api/v1/admin/accounts", "/unknown-path", "/error" })
	void protectedRoutesWithoutATokenStillReturn401(String path) throws Exception {
		var response = get(path, null);

		assertThat(response.statusCode()).isEqualTo(401);
		assertThat(response.body()).contains("UNAUTHORIZED");
	}

	private HttpResponse<String> get(String path, String token) throws Exception {
		var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
		if (token != null) {
			request.header("X-MentalBridge-Service-Token", token);
		}
		try (var client = HttpClient.newHttpClient()) {
			return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
		}
	}

	@EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
	@EnableConfigurationProperties(JwtProperties.class)
	@Import({ SecurityConfiguration.class, SecurityProblemSupport.class, ApiExceptionHandler.class,
			InternalNotificationDeliveryController.class, FailingController.class })
	static class TestApplication {
	}

	@RestController
	static class FailingController {
		@GetMapping("/api/v1/auth/refresh")
		String fail() {
			throw new IllegalStateException("synthetic-internal-detail");
		}
	}

}
