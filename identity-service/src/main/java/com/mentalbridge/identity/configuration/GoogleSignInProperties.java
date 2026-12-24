package com.mentalbridge.identity.configuration;

import java.net.URI;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mentalbridge.identity.google-sign-in")
public record GoogleSignInProperties(String clientId, String clientSecret, URI tokenUri, String jwkSetUri) {

	public GoogleSignInProperties {
		tokenUri = tokenUri == null ? URI.create("https://oauth2.googleapis.com/token") : tokenUri;
		jwkSetUri = jwkSetUri == null || jwkSetUri.isBlank() ? "https://www.googleapis.com/oauth2/v3/certs" : jwkSetUri;
	}

	public boolean configured() {
		return clientId != null && !clientId.isBlank() && clientSecret != null && !clientSecret.isBlank();
	}

}
