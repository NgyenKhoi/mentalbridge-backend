package com.mentalbridge.consultation.earnings;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;

/** Casso PayKit account-holder lookup used to verify a PayOS payout destination without an admin. */
@Service
public class PayoutAccountLookup {

	private static final Logger log = LoggerFactory.getLogger(PayoutAccountLookup.class);
	private static final URI TOKEN = URI.create("https://openapi.casso.vn/oauth/token");
	private static final URI LOOKUP = URI.create("https://openapi.casso.vn/paykit/v1/lookup");
	// Casso documents "42" as an invalid or non-existent account; other business codes stay inconclusive.
	private static final String ACCOUNT_NOT_FOUND = "42";
	private final HttpClient client;
	private final ObjectMapper json;
	private final Clock clock;
	private final PayoutProperties properties;
	private String token;
	private Instant tokenExpiresAt = Instant.MIN;

	@Autowired
	public PayoutAccountLookup(ObjectMapper json, Clock clock, PayoutProperties properties) {
		this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
				.followRedirects(HttpClient.Redirect.NEVER).build(), json, clock, properties);
	}

	PayoutAccountLookup(HttpClient client, ObjectMapper json, Clock clock, PayoutProperties properties) {
		this.client = client;
		this.json = json;
		this.clock = clock;
		this.properties = properties;
	}

	public Result lookup(String bin, String accountNumber) {
		if (properties.getCassoLookupClientId().isBlank() || properties.getCassoLookupClientSecret().isBlank()
				|| !bin.matches("[0-9]{6}") || !accountNumber.matches("[0-9]{6,19}")) return Result.UNAVAILABLE;
		try {
			var response = post(LOOKUP, Map.of("bin", bin, "accountNumber", accountNumber), bearer());
			if (response.statusCode() == 401) clearToken();
			if (response.statusCode() != 200) return unavailable("lookup HTTP " + response.statusCode());
			var root = json.readTree(response.body());
			var code = root.path("code").asText();
			if (ACCOUNT_NOT_FOUND.equals(code)) return Result.NOT_FOUND;
			var name = root.path("data").path("accountName");
			if (!"00".equals(code) || !name.isTextual() || normalize(name.textValue()).isEmpty()) {
				return unavailable("lookup code " + (code.matches("[0-9A-Za-z_]{1,32}") ? code : "?"));
			}
			return Result.found(name.textValue());
		}
		catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			return Result.UNAVAILABLE;
		}
		catch (Exception exception) {
			return unavailable(exception.getClass().getSimpleName());
		}
	}

	/** Upper-case Latin letters and single spaces only, so "Nguyễn Văn Ánh" equals "NGUYEN VAN ANH". */
	static String normalize(String name) {
		var plain = Normalizer.normalize(name.replace('đ', 'd').replace('Đ', 'D'), Normalizer.Form.NFD)
				.replaceAll("\\p{M}", "");
		return plain.toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z]+", " ").trim();
	}

	private synchronized String bearer() throws Exception {
		if (token != null && clock.instant().isBefore(tokenExpiresAt)) return token;
		var response = post(TOKEN, Map.of("app_id", properties.getCassoLookupClientId(),
				"app_secret", properties.getCassoLookupClientSecret()), null);
		var root = json.readTree(response.body());
		var value = root.path("access_token");
		if (response.statusCode() != 200 || !value.isTextual()) {
			throw new IllegalStateException("token HTTP " + response.statusCode());
		}
		token = value.textValue();
		tokenExpiresAt = clock.instant().plusSeconds(Math.max(0, root.path("expires_in").asLong(0) - 60));
		return token;
	}

	private synchronized void clearToken() {
		token = null;
	}

	private HttpResponse<byte[]> post(URI uri, Map<String, String> body, String bearer) throws Exception {
		var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
				.header("Content-Type", "application/json").header("Accept", "application/json")
				.POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
		if (bearer != null) request.header("Authorization", "Bearer " + bearer);
		return client.send(request.build(), PayoutBankDirectory.boundedBody());
	}

	private static Result unavailable(String reason) {
		// Only a safe reason: never the token, account number or holder name.
		log.warn("Payout account lookup unavailable: {}", reason);
		return Result.UNAVAILABLE;
	}

	public record Result(Outcome outcome, String accountName) {
		static final Result UNAVAILABLE = new Result(Outcome.UNAVAILABLE, null);
		static final Result NOT_FOUND = new Result(Outcome.NOT_FOUND, null);
		static Result found(String accountName) { return new Result(Outcome.FOUND, accountName); }
	}

	public enum Outcome { FOUND, NOT_FOUND, UNAVAILABLE }
}
