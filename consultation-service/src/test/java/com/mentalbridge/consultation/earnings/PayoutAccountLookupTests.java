package com.mentalbridge.consultation.earnings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class PayoutAccountLookupTests {

	private final Clock clock = Clock.fixed(Instant.parse("2026-12-04T00:00:00Z"), ZoneOffset.UTC);

	@Test
	void foundAndMissingAccountsReuseOneTokenAndOtherAnswersAreInconclusive() throws Exception {
		var http = new ScriptedHttp(
				reply(200, "{\"access_token\":\"synthetic-token\",\"token_type\":\"Bearer\",\"expires_in\":900}"),
				reply(200, "{\"code\":\"00\",\"desc\":\"Success\",\"data\":{\"accountName\":\"NGUYEN VAN A\"}}"),
				reply(200, "{\"code\":\"42\",\"desc\":\"Invalid account\",\"data\":null}"),
				reply(200, "{\"code\":\"41\",\"desc\":\"Unsupported\",\"data\":null}"),
				reply(403, "{\"error\":\"plan_required\"}"),
				reply(429, "{\"error\":\"quota_exceeded\"}"));
		var lookup = new PayoutAccountLookup(http.client, new ObjectMapper(), clock, configured());

		assertThat(lookup.lookup("970436", "1234567890")).isEqualTo(PayoutAccountLookup.Result.found("NGUYEN VAN A"));
		assertThat(lookup.lookup("970436", "1234567890")).isEqualTo(PayoutAccountLookup.Result.NOT_FOUND);
		assertThat(lookup.lookup("970436", "1234567890")).isEqualTo(PayoutAccountLookup.Result.UNAVAILABLE);
		assertThat(lookup.lookup("970436", "1234567890")).isEqualTo(PayoutAccountLookup.Result.UNAVAILABLE);
		assertThat(lookup.lookup("970436", "1234567890")).isEqualTo(PayoutAccountLookup.Result.UNAVAILABLE);

		assertThat(http.sent).hasSize(6);
		assertThat(http.sent.get(0).uri().toString()).isEqualTo("https://openapi.casso.vn/oauth/token");
		assertThat(http.sent.get(1).uri().toString()).isEqualTo("https://openapi.casso.vn/paykit/v1/lookup");
		assertThat(http.sent.get(1).headers().firstValue("Authorization")).hasValue("Bearer synthetic-token");
		assertThat(http.sent.stream().filter(request -> request.uri().getPath().equals("/oauth/token"))).hasSize(1);
	}

	@Test
	void expiredTokenIsDroppedAndTokenFailureIsInconclusive() throws Exception {
		var http = new ScriptedHttp(
				reply(200, "{\"access_token\":\"first\",\"expires_in\":900}"),
				reply(401, "{\"error\":\"unauthorized\"}"),
				reply(500, "upstream"));
		var lookup = new PayoutAccountLookup(http.client, new ObjectMapper(), clock, configured());
		assertThat(lookup.lookup("970436", "1234567890")).isEqualTo(PayoutAccountLookup.Result.UNAVAILABLE);
		assertThat(lookup.lookup("970436", "1234567890")).isEqualTo(PayoutAccountLookup.Result.UNAVAILABLE);
		assertThat(http.sent.get(2).uri().getPath()).isEqualTo("/oauth/token");
	}

	@Test
	void missingKeysOrOutOfRangeAccountsNeverCallCasso() throws Exception {
		var client = mock(HttpClient.class);
		var lookup = new PayoutAccountLookup(client, new ObjectMapper(), clock, new PayoutProperties());
		assertThat(lookup.lookup("970436", "1234567890")).isEqualTo(PayoutAccountLookup.Result.UNAVAILABLE);
		var configured = new PayoutAccountLookup(client, new ObjectMapper(), clock, configured());
		assertThat(configured.lookup("970436", "12345678901234567890")).isEqualTo(PayoutAccountLookup.Result.UNAVAILABLE);
		verifyNoInteractions(client);
	}

	@Test
	void namesCompareWithoutDiacriticsCaseOrPunctuation() {
		assertThat(PayoutAccountLookup.normalize("  ThS. Nguyễn  Văn Ánh-Đức ")).isEqualTo("THS NGUYEN VAN ANH DUC");
		assertThat(PayoutAccountLookup.normalize("đỗ thị hằng")).isEqualTo("DO THI HANG");
	}

	private static PayoutProperties configured() {
		var properties = new PayoutProperties();
		properties.setCassoLookupClientId("synthetic-app");
		properties.setCassoLookupClientSecret("synthetic-secret");
		return properties;
	}

	@SuppressWarnings("unchecked")
	private static HttpResponse<byte[]> reply(int status, String body) {
		var response = (HttpResponse<byte[]>) mock(HttpResponse.class);
		when(response.statusCode()).thenReturn(status);
		when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
		return response;
	}

	private static final class ScriptedHttp {
		final HttpClient client = mock(HttpClient.class);
		final List<HttpRequest> sent = new ArrayList<>();

		@SafeVarargs
		ScriptedHttp(HttpResponse<byte[]>... replies) throws Exception {
			var queue = new ArrayDeque<>(List.of(replies));
			when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
				sent.add(call.getArgument(0));
				return queue.removeFirst();
			});
		}
	}
}
