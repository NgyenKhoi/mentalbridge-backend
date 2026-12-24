package com.mentalbridge.identity.authentication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.mentalbridge.identity.authentication.GoogleSignInException.Reason;
import com.mentalbridge.identity.configuration.GoogleSignInProperties;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;

class GoogleTokenExchangeTests {

	private static final String CLIENT_ID = "client-123.apps.googleusercontent.com";
	private static final URI TOKEN_URI = URI.create("https://oauth2.example.test/token");
	private static final KeyPair GOOGLE_KEY = keyPair();
	private static final KeyPair OTHER_KEY = keyPair();

	private final GoogleSignInProperties properties = new GoogleSignInProperties(CLIENT_ID, "secret", TOKEN_URI, null);

	@Test
	void exchangesTheCodeWithPkceAndReturnsTheVerifiedIdentity() {
		var builder = RestClient.builder();
		var server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo(TOKEN_URI)).andExpect(method(HttpMethod.POST))
				.andExpect(content().formDataContains(java.util.Map.of("grant_type", "authorization_code", "code",
						"the-code", "code_verifier", "v".repeat(43), "client_id", CLIENT_ID, "client_secret", "secret",
						"redirect_uri", "http://localhost:3000/api/identity/google/callback")))
				.andRespond(withSuccess("{\"id_token\":\"" + token(GOOGLE_KEY, claims -> {
				}) + "\"}", MediaType.APPLICATION_JSON));

		var identity = exchange(builder).exchange("the-code", "v".repeat(43),
				"http://localhost:3000/api/identity/google/callback");

		assertThat(identity).isEqualTo(new GoogleTokenExchange.GoogleIdentity("google-sub-1", "Person@Example.com"));
		server.verify();
	}

	@Test
	void googleRefusingTheCodeIsRejectedAndAnOutageIsUnavailable() {
		var builder = RestClient.builder();
		var server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo(TOKEN_URI)).andRespond(withBadRequest());
		server.expect(requestTo(TOKEN_URI)).andRespond(withServerError());
		var exchange = exchange(builder);

		assertReason(() -> exchange.exchange("bad", "v".repeat(43), "http://localhost:3000/cb"), Reason.REJECTED);
		assertReason(() -> exchange.exchange("bad", "v".repeat(43), "http://localhost:3000/cb"), Reason.UNAVAILABLE);
	}

	@Test
	void missingConfigurationIsUnavailableWithoutCallingGoogle() {
		var builder = RestClient.builder();
		MockRestServiceServer.bindTo(builder).build();
		var exchange = new GoogleTokenExchange(builder, new GoogleSignInProperties("", "", TOKEN_URI, null), decoder());

		assertReason(() -> exchange.exchange("code", "v".repeat(43), "http://localhost:3000/cb"), Reason.UNAVAILABLE);
	}

	@Test
	void idTokenClaimsAreVerifiedBeforeAnIdentityIsReturned() {
		var exchange = exchange(RestClient.builder());

		assertReason(() -> exchange.verify(token(OTHER_KEY, claims -> {
		})), Reason.REJECTED);
		assertReason(() -> exchange.verify(token(GOOGLE_KEY, claims -> claims.audience(List.of("other-client")))),
				Reason.REJECTED);
		assertReason(() -> exchange.verify(token(GOOGLE_KEY, claims -> claims.issuer("https://evil.example"))),
				Reason.REJECTED);
		assertReason(() -> exchange.verify(token(GOOGLE_KEY,
				claims -> claims.issuedAt(Instant.now().minusSeconds(7200)).expiresAt(Instant.now().minusSeconds(3600)))),
				Reason.REJECTED);
		assertReason(() -> exchange.verify(token(GOOGLE_KEY, claims -> claims.claim("email_verified", false))),
				Reason.EMAIL_UNVERIFIED);
		assertThat(exchange.verify(token(GOOGLE_KEY, claims -> claims.issuer("accounts.google.com"))).subject())
				.isEqualTo("google-sub-1");
	}

	private GoogleTokenExchange exchange(RestClient.Builder builder) {
		return new GoogleTokenExchange(builder, properties, decoder());
	}

	private static NimbusJwtDecoder decoder() {
		return NimbusJwtDecoder.withPublicKey((RSAPublicKey) GOOGLE_KEY.getPublic()).build();
	}

	private static String token(KeyPair key, Consumer<JwtClaimsSet.Builder> customize) {
		var rsa = new RSAKey.Builder((RSAPublicKey) key.getPublic()).privateKey((RSAPrivateKey) key.getPrivate())
				.keyID("google-test").build();
		var encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(rsa)));
		var now = Instant.now();
		var claims = JwtClaimsSet.builder().issuer("https://accounts.google.com").audience(List.of(CLIENT_ID))
				.subject("google-sub-1").issuedAt(now).expiresAt(now.plusSeconds(600))
				.claim("email", "Person@Example.com").claim("email_verified", true);
		customize.accept(claims);
		var header = JwsHeader.with(SignatureAlgorithm.RS256).keyId("google-test").build();
		return encoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
	}

	private static void assertReason(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, Reason reason) {
		assertThatThrownBy(call).isInstanceOfSatisfying(GoogleSignInException.class,
				exception -> assertThat(exception.reason()).isEqualTo(reason));
	}

	private static KeyPair keyPair() {
		try {
			var generator = KeyPairGenerator.getInstance("RSA");
			generator.initialize(2048);
			return generator.generateKeyPair();
		}
		catch (Exception exception) {
			throw new IllegalStateException(exception);
		}
	}

}
