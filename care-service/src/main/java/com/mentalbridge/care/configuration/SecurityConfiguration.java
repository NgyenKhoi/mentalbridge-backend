package com.mentalbridge.care.configuration;

import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;

import com.mentalbridge.care.shared.SecurityProblemSupport;

import jakarta.servlet.DispatcherType;

@Configuration(proxyBeanMethods = false)
public class SecurityConfiguration {

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http,
			Converter<Jwt, AbstractAuthenticationToken> jwtAuthenticationConverter,
			SecurityProblemSupport securityProblems, IdentityAccountStatusVerifier accountStatus) throws Exception {
		http.csrf(csrf -> csrf.disable())
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.authorizeHttpRequests(authorize -> authorize
						.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
						.requestMatchers("/actuator/health", "/actuator/health/**", "/v3/api-docs/**", "/swagger-ui/**").permitAll()
						.requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
						.requestMatchers("/api/v1/questionnaires/**", "/api/v1/privacy-disclosures/**",
								"/api/v1/ai-processing-disclosures/**",
								"/api/v1/ai-context-processing-disclosures/**",
								"/api/v1/anonymous-assessment-sessions/**", "/api/v1/safety-directory-lookups")
						.permitAll()
						.requestMatchers("/api/v1/profile/**", "/api/v1/consents/**",
								"/api/v1/consent-decisions/**", "/api/v1/assessments/**",
								"/api/v1/screening-episodes/**", "/api/v1/guided-journey/**", "/api/v1/home-next-step",
								"/api/v1/support-evaluations/**", "/api/v2/support-evaluations/**",
								"/api/v1/support-guides/**", "/api/v1/support-plans/**",
								"/api/v2/support-plans/**", "/api/v2/support-plan-occurrences/**",
								"/api/v2/support-plan-personalization/**",
								"/api/v1/plan-change-requests/**",
								"/api/v1/support-plan-occurrences/**", "/api/v1/reassessment-summaries/**",
								"/api/v1/reassessment-self-reports/**",
								"/api/v1/consultation-briefs/**", "/api/v1/activity-dashboard").hasRole("USER")
						.requestMatchers("/api/v1/specialist/consultation-briefs/**",
								"/api/v1/specialist/client-continuity",
								"/api/v1/specialist/plan-change-requests/**").hasRole("SPECIALIST")
						.anyRequest().authenticated())
				.exceptionHandling(errors -> errors.authenticationEntryPoint(securityProblems)
						.accessDeniedHandler(securityProblems))
				.oauth2ResourceServer(resourceServer -> resourceServer
						.jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter)))
				.addFilterAfter(new AccountStatusEnforcementFilter(accountStatus, securityProblems,
						"/actuator/health", "/actuator/health/**", "/v3/api-docs/**", "/swagger-ui/**",
						"/api/v1/questionnaires/**", "/api/v1/privacy-disclosures/**",
						"/api/v1/ai-processing-disclosures/**", "/api/v1/anonymous-assessment-sessions/**",
						"/api/v1/ai-context-processing-disclosures/**",
						"/api/v1/safety-directory-lookups"), BearerTokenAuthenticationFilter.class);
		return http.build();
	}

	@Bean
	JwtDecoder jwtDecoder(CareJwtProperties properties) {
		var decoder = NimbusJwtDecoder.withPublicKey(publicKey(properties.publicKey()))
				.signatureAlgorithm(SignatureAlgorithm.RS256).build();
		var issuer = JwtValidators.createDefaultWithIssuer(properties.issuer());
		var audience = new JwtClaimValidator<java.util.List<String>>("aud",
				audiences -> audiences != null && audiences.contains(properties.audience()));
		decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(issuer, audience));
		return decoder;
	}

	@Bean
	Converter<Jwt, AbstractAuthenticationToken> jwtAuthenticationConverter() {
		var authorities = new JwtGrantedAuthoritiesConverter();
		authorities.setAuthoritiesClaimName("roles");
		authorities.setAuthorityPrefix("ROLE_");
		var converter = new JwtAuthenticationConverter();
		converter.setJwtGrantedAuthoritiesConverter(authorities);
		return converter;
	}

	private RSAPublicKey publicKey(String pem) {
		try {
			var bytes = Base64.getDecoder().decode(stripPem(pem));
			return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(bytes));
		}
		catch (Exception exception) {
			throw new IllegalStateException("Care JWT public key is invalid", exception);
		}
	}

	private String stripPem(String pem) {
		return pem.replace("\\n", "\n").replace("-----BEGIN PUBLIC KEY-----", "")
				.replace("-----END PUBLIC KEY-----", "").replaceAll("\\s", "");
	}
}
