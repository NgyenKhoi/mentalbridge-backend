package com.mentalbridge.care.support;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.mentalbridge.care.CareTestProperties;
import com.mentalbridge.care.TestcontainersConfiguration;

/** MB-1541: Report5 UTCIDs for MB-034 (view saved SupportEvaluation). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class SupportEvaluationReadGapIntegrationTests extends CareTestProperties {

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;

	@Test
	void mb034Utcid03UnknownEvaluationIdReturnsNotFound() throws Exception {
		mvc.perform(get("/api/v1/support-evaluations/{id}", UUID.randomUUID()).with(user(insertProfile())))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("SUPPORT_EVALUATION_NOT_FOUND"))
				.andExpect(jsonPath("$.detail").value("Support evaluation was not found"));
	}

	@Test
	void mb034Utcid04MalformedEvaluationIdFailsValidation() throws Exception {
		mvc.perform(get("/api/v1/support-evaluations/{id}", "not-a-uuid").with(user(insertProfile())))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.title").value("Request validation failed"));
	}

	@Test
	void mb034Utcid05MissingBearerTokenIsUnauthenticated() throws Exception {
		mvc.perform(get("/api/v1/support-evaluations/{id}", UUID.randomUUID()))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
				.andExpect(jsonPath("$.title").value("Authentication is required"));
	}

	private UUID insertProfile() {
		var userId = UUID.randomUUID();
		jdbc.sql("insert into user_profile (account_id,display_name) values (:id,'Evaluation read user')")
				.param("id", userId).update();
		return userId;
	}

	private RequestPostProcessor user(UUID userId) {
		return jwt().jwt(token -> token.subject(userId.toString()).tokenValue("synthetic-user-token"))
				.authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}
}
