package com.mentalbridge.care.supportplan;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.cloud.openfeign.support.SpringMvcContract;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.format.support.DefaultFormattingConversionService;

import com.fasterxml.jackson.databind.ObjectMapper;

import feign.Feign;
import feign.Response;
import feign.Retryer;
import feign.jackson.JacksonDecoder;

class EmotionCheckInEvidenceDateFormattingTests {

	@ParameterizedTest
	@ValueSource(strings = { "en-US", "vi-VN", "en-GB" })
	void sendsTheIsoOwnerDateWithTheApplicationFormattingService(String languageTag) throws Exception {
		var path = new AtomicReference<String>();
		LocaleContextHolder.setLocale(Locale.forLanguageTag(languageTag));
		try {
			var client = Feign.builder()
					.contract(new SpringMvcContract(List.of(), new DefaultFormattingConversionService()))
					.client((request, options) -> {
						path.set(URI.create(request.url()).getRawPath());
						return Response.builder().status(200).reason("OK").request(request)
								.headers(Map.of("Content-Type", List.of("application/json")))
								.body("""
										{"schemaVersion":"emotion-check-in-completion-evidence-v1",
										"subjectUserId":"10000000-0000-4000-8000-000000000001",
										"localDate":"2026-11-28","state":"MISSING","fact":null,
										"verifiedAt":"2026-11-28T01:00:00Z"}
										""", StandardCharsets.UTF_8).build();
					})
					.decoder(new JacksonDecoder(new ObjectMapper().findAndRegisterModules()))
					.retryer(Retryer.NEVER_RETRY)
					.target(EmotionCheckInEvidenceHttpClient.class, "http://emotion.test");
			client.read("Bearer synthetic-token", "synthetic-correlation", LocalDate.parse("2026-11-28"));
			assertThat(path.get()).isEqualTo("/api/v1/emotion-check-ins/2026-11-28/completion-evidence");
		}
		finally {
			LocaleContextHolder.resetLocaleContext();
		}
	}
}
