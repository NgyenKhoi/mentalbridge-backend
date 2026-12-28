package com.mentalbridge.care.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.ConversionNotSupportedException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureWebMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.care.CareTestProperties;
import com.mentalbridge.care.consent.VoiceConsentProperties;
import com.mentalbridge.care.consent.VoiceProblemSupport;
import com.mentalbridge.care.shared.ApiExceptionHandler;
import com.mentalbridge.care.shared.SecurityProblemSupport;

@SpringBootTest(classes = ErrorDispatchHttpTests.Application.class,
		webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "springdotenv.enabled=false")
@AutoConfigureWebMvc
@ExtendWith(OutputCaptureExtension.class)
class ErrorDispatchHttpTests extends CareTestProperties {
	private static final String PUBLIC = "/api/v1/questionnaires/error-test";
	private static final String VOICE_TOKEN = "synthetic-journal-to-care-token-at-least-32-characters";
	private static final String PRIVATE_DETAIL = "synthetic private answer";

	@LocalServerPort int port;
	@Autowired ObjectMapper mapper;

	@Test
	void unhandledFailureOnPublicRouteReturnsStable500AndLogsOnlyCategoryAndCorrelation(CapturedOutput output)
			throws Exception {
		var correlationId = UUID.randomUUID();
		var response = send(request(PUBLIC + "/failure").header("X-Correlation-Id", correlationId.toString()).GET());

		assertThat(response.statusCode()).isEqualTo(500);
		assertProblem(response, "INTERNAL_ERROR");
		assertThat(mapper.readTree(response.body()).path("correlationId").asText()).isEqualTo(correlationId.toString());
		assertThat(response.body()).doesNotContain(PRIVATE_DETAIL);
		assertThat(output.getAll()).contains("correlationId=" + correlationId, "IllegalStateException")
				.doesNotContain(PRIVATE_DETAIL);
	}

	@Test
	void springClientErrorsOnPublicRouteKeepTheirStatus() throws Exception {
		var method = send(request(PUBLIC + "/command").GET());
		assertThat(method.statusCode()).isEqualTo(405);
		assertThat(method.headers().firstValue("Allow")).contains("POST");
		assertProblem(method, "METHOD_NOT_ALLOWED");

		var mediaType = send(request(PUBLIC + "/command").header("Content-Type", "text/plain")
				.POST(HttpRequest.BodyPublishers.ofString("text")));
		assertThat(mediaType.statusCode()).isEqualTo(415);
		assertProblem(mediaType, "UNSUPPORTED_MEDIA_TYPE");

		var missing = send(request(PUBLIC + "/unknown").GET());
		assertThat(missing.statusCode()).isEqualTo(404);
		assertProblem(missing, "NOT_FOUND");

		var parameter = send(request(PUBLIC + "/parameter").GET());
		assertThat(parameter.statusCode()).isEqualTo(400);
		assertProblem(parameter, "VALIDATION_FAILED");

		for (var path : java.util.List.of("/mismatch", "/binding")) {
			var binding = send(request(PUBLIC + path).GET());
			assertThat(binding.statusCode()).as(path).isEqualTo(400);
			assertProblem(binding, "VALIDATION_FAILED");
		}
	}

	@Test
	void unsupportedServerConversionStays500() throws Exception {
		var response = send(request(PUBLIC + "/conversion").GET());
		assertThat(response.statusCode()).isEqualTo(500);
		assertProblem(response, "INTERNAL_ERROR");
	}

	@Test
	void containerErrorDispatchKeepsTheOriginalStatus() throws Exception {
		assertThat(send(request(PUBLIC + "/container")).statusCode()).isEqualTo(503);
	}

	@Test
	void voiceChainErrorDispatchIsServedByTheMainChain() throws Exception {
		assertThat(send(request(VoiceConsentSecurityConfiguration.AUTHORIZATION_PATH)
				.header("X-MentalBridge-Voice-Care-Token", VOICE_TOKEN).header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString("{}"))).statusCode()).isEqualTo(503);
	}

	@Test
	void securityDecisionsStillReturn401WithoutAToken() throws Exception {
		for (var path : java.util.List.of("/api/v1/profile", "/api/v1/unmapped", "/error", PUBLIC + "/denied")) {
			var response = send(request(path).GET());
			assertThat(response.statusCode()).as(path).isEqualTo(401);
			assertProblem(response, "UNAUTHENTICATED");
		}
	}

	private HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
	}

	private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
		try (var client = HttpClient.newHttpClient()) {
			return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
		}
	}

	private void assertProblem(HttpResponse<String> response, String code) throws Exception {
		assertThat(response.headers().firstValue("Content-Type").orElse(""))
				.startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		JsonNode problem = mapper.readTree(response.body());
		assertThat(problem.path("code").asText()).isEqualTo(code);
		assertThat(problem.path("status").asInt()).isEqualTo(response.statusCode());
		assertThat(UUID.fromString(problem.path("correlationId").asText())).isNotNull();
	}

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties({ CareJwtProperties.class, SupportPlanCompanionClientProperties.class })
	@ImportAutoConfiguration({ JacksonAutoConfiguration.class, Jackson2AutoConfiguration.class,
			SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
			SecurityFilterAutoConfiguration.class, TomcatServletWebServerAutoConfiguration.class,
			DispatcherServletAutoConfiguration.class })
	@Import({ SecurityConfiguration.class, VoiceConsentSecurityConfiguration.class, SecurityProblemSupport.class,
			VoiceProblemSupport.class, ApiExceptionHandler.class, FailingController.class })
	static class Application {
		@Bean VoiceConsentProperties voiceConsentProperties() {
			return new VoiceConsentProperties(VOICE_TOKEN, "synthetic-hmac-at-least-32-characters");
		}
	}

	@RestController
	static class FailingController {
		@GetMapping(PUBLIC + "/failure")
		String failure() { throw new IllegalStateException(PRIVATE_DETAIL); }

		@PostMapping(path = PUBLIC + "/command", consumes = MediaType.APPLICATION_JSON_VALUE)
		String command(@RequestBody String body) { return body; }

		@GetMapping(PUBLIC + "/parameter")
		String parameter(@RequestParam String required) { return required; }

		@GetMapping(PUBLIC + "/mismatch")
		String mismatch() { throw new TypeMismatchException("synthetic", Integer.class); }

		@GetMapping(PUBLIC + "/binding")
		String binding() throws BindException { throw new BindException(new Object(), "synthetic"); }

		@GetMapping(PUBLIC + "/conversion")
		String conversion() { throw new ConversionNotSupportedException("synthetic", Integer.class, null); }

		@GetMapping(PUBLIC + "/denied")
		String denied() { throw new AccessDeniedException("synthetic denial"); }

		@GetMapping(PUBLIC + "/container")
		void container(HttpServletResponse response) throws IOException { response.sendError(503); }

		@PostMapping(VoiceConsentSecurityConfiguration.AUTHORIZATION_PATH)
		void voice(HttpServletResponse response) throws IOException { response.sendError(503); }
	}
}
