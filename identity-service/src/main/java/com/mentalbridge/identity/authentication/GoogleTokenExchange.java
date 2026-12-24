package com.mentalbridge.identity.authentication;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.mentalbridge.identity.authentication.GoogleSignInException.Reason;
import com.mentalbridge.identity.configuration.GoogleSignInProperties;

/** Exchanges a Google authorization code server-side and returns only a verified Google identity. */
@Component
public class GoogleTokenExchange {

	private static final Set<String> GOOGLE_ISSUERS = Set.of("https://accounts.google.com", "accounts.google.com");

	private final RestClient client;
	private final GoogleSignInProperties properties;
	private final JwtDecoder decoder;

	@Autowired
	public GoogleTokenExchange(RestClient.Builder builder, GoogleSignInProperties properties) {
		this(builder, properties, NimbusJwtDecoder.withJwkSetUri(properties.jwkSetUri()).build());
	}

	GoogleTokenExchange(RestClient.Builder builder, GoogleSignInProperties properties, JwtDecoder decoder) {
		this.client = builder.build();
		this.properties = properties;
		this.decoder = decoder;
		if (decoder instanceof NimbusJwtDecoder nimbus) {
			nimbus.setJwtValidator(validator(properties.clientId()));
		}
	}

	public GoogleIdentity exchange(String code, String codeVerifier, String redirectUri) {
		if (!properties.configured()) {
			throw new GoogleSignInException(Reason.UNAVAILABLE);
		}
		var form = new LinkedMultiValueMap<String, String>();
		form.add("grant_type", "authorization_code");
		form.add("code", code);
		form.add("code_verifier", codeVerifier);
		form.add("redirect_uri", redirectUri);
		form.add("client_id", properties.clientId());
		form.add("client_secret", properties.clientSecret());
		Map<?, ?> response;
		try {
			response = client.post().uri(properties.tokenUri()).contentType(MediaType.APPLICATION_FORM_URLENCODED)
					.body(form).retrieve().body(Map.class);
		}
		catch (HttpClientErrorException exception) {
			throw new GoogleSignInException(Reason.REJECTED);
		}
		catch (RestClientException exception) {
			throw new GoogleSignInException(Reason.UNAVAILABLE);
		}
		if (response == null || !(response.get("id_token") instanceof String idToken) || idToken.isBlank()) {
			throw new GoogleSignInException(Reason.REJECTED);
		}
		return verify(idToken);
	}

	GoogleIdentity verify(String idToken) {
		Jwt jwt;
		try {
			jwt = decoder.decode(idToken);
		}
		catch (BadJwtException exception) {
			throw new GoogleSignInException(Reason.REJECTED);
		}
		catch (JwtException exception) {
			throw new GoogleSignInException(Reason.UNAVAILABLE);
		}
		var email = jwt.getClaimAsString("email");
		if (jwt.getSubject() == null || jwt.getSubject().isBlank() || email == null || email.isBlank()) {
			throw new GoogleSignInException(Reason.REJECTED);
		}
		// SRS BR-29: link only an identity whose email the provider has verified.
		if (!Boolean.TRUE.equals(jwt.getClaimAsBoolean("email_verified"))) {
			throw new GoogleSignInException(Reason.EMAIL_UNVERIFIED);
		}
		return new GoogleIdentity(jwt.getSubject(), email);
	}

	static OAuth2TokenValidator<Jwt> validator(String clientId) {
		return new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(),
				new JwtClaimValidator<Object>(JwtClaimNames.ISS,
						issuer -> issuer != null && GOOGLE_ISSUERS.contains(issuer.toString())),
				new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
						audience -> audience != null && clientId != null && audience.contains(clientId)));
	}

	public record GoogleIdentity(String subject, String email) {
	}

}
