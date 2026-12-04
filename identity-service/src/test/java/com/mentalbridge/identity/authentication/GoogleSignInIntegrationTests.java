package com.mentalbridge.identity.authentication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.mentalbridge.identity.IdentityTestProperties;
import com.mentalbridge.identity.TestcontainersConfiguration;
import com.mentalbridge.identity.authentication.GoogleSignInException.Reason;
import com.mentalbridge.identity.authentication.GoogleTokenExchange.GoogleIdentity;
import com.mentalbridge.identity.registration.VerificationDelivery;

@Import({ TestcontainersConfiguration.class, IdentitySessionFlowIntegrationTests.CaptureConfiguration.class })
@SpringBootTest
@AutoConfigureMockMvc
class GoogleSignInIntegrationTests extends IdentityTestProperties {

	private static final String PASSWORD = "correct-horse-battery-staple";

	@Autowired
	private MockMvc mvc;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private IdentitySessionFlowIntegrationTests.VerificationCapture verificationCapture;

	@MockitoBean
	private GoogleTokenExchange googleTokens;

	@MockitoBean
	private VerificationDelivery verificationDelivery;

	@Test
	void newGoogleUserGetsAnActivePasswordlessUserAccountAndReturnsToIt() throws Exception {
		googleReturns("code-new", "sub-new", "New.Person@Example.com");

		google("code-new").andExpect(status().isOk()).andExpect(jsonPath("$.accessToken").isNotEmpty())
				.andExpect(jsonPath("$.refreshToken").isNotEmpty());

		var account = account("new.person@example.com");
		assertThat(account.status()).isEqualTo("ACTIVE");
		assertThat(account.role()).isEqualTo("USER");
		assertThat(account.passwordHash()).isNull();
		assertThat(account.verified()).isTrue();
		assertThat(linkedAccount("sub-new")).isEqualTo(account.id());
		assertThat(jdbc.sql("select message_type from outbox_event where aggregate_id = :id")
				.param("id", account.id()).query(String.class).list())
				.contains("identity.account.registered", "identity.account.email-verified");

		google("code-new").andExpect(status().isOk());
		assertThat(jdbc.sql("select count(*) from account where email = 'new.person@example.com'").query(Long.class)
				.single()).isOne();
		login("new.person@example.com", PASSWORD).andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
	}

	@Test
	void existingPasswordAccountIsMergedAndKeepsItsPassword() throws Exception {
		register("merge@example.com", "google-merge-key-0001");
		verify();
		googleReturns("code-merge", "sub-merge", "merge@example.com");

		google("code-merge").andExpect(status().isOk());

		assertThat(linkedAccount("sub-merge")).isEqualTo(account("merge@example.com").id());
		login("merge@example.com", PASSWORD).andExpect(status().isOk());
	}

	@Test
	void newGoogleSpecialistGetsTheSelectedRoleAndKeepsItOnGenericLogin() throws Exception {
		googleReturns("code-specialist", "sub-specialist", "specialist@example.com");

		google("code-specialist", "SPECIALIST").andExpect(status().isOk());
		var account = account("specialist@example.com");
		assertThat(account.role()).isEqualTo("SPECIALIST");
		assertThat(account.status()).isEqualTo("ACTIVE");
		assertThat(account.verified()).isTrue();
		assertThat(account.passwordHash()).isNull();
		assertThat(linkedAccount("sub-specialist")).isEqualTo(account.id());
		assertThat(jdbc.sql("select payload ->> 'actorType' from outbox_event where aggregate_id = :id and message_type = 'identity.account.registered'")
				.param("id", account.id()).query(String.class).single()).isEqualTo("SPECIALIST");

		google("code-specialist").andExpect(status().isOk());
		assertThat(account("specialist@example.com").id()).isEqualTo(account.id());
		assertThat(account("specialist@example.com").role()).isEqualTo("SPECIALIST");
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void existingSpecialistByEmailKeepsItsRoleDuringGoogleLogin(boolean verified) throws Exception {
		var email = "existing-specialist-" + verified + "@example.com";
		register(email, "google-specialist-key-" + verified, "SPECIALIST");
		if (verified) verify();
		var before = account(email);
		googleReturns("specialist-" + verified, "sub-existing-specialist-" + verified, email);

		google("specialist-" + verified).andExpect(status().isOk());

		var after = account(email);
		assertThat(after.id()).isEqualTo(before.id());
		assertThat(after.role()).isEqualTo("SPECIALIST");
		assertThat(after.status()).isEqualTo("ACTIVE");
		assertThat(linkedAccount("sub-existing-specialist-" + verified)).isEqualTo(before.id());
		if (verified) login(email, PASSWORD).andExpect(status().isOk());
		else assertThat(after.passwordHash()).isNull();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void conflictingRoleDoesNotActivateOrLinkAnEmailMatchedAccount(boolean verified) throws Exception {
		var email = "role-conflict-" + verified + "@example.com";
		register(email, "google-conflict-key-" + verified);
		if (verified) verify();
		var before = account(email);
		var events = countForAccount("outbox_event", "aggregate_id", before.id());
		googleReturns("conflict-" + verified, "sub-conflict-" + verified, email);

		google("conflict-" + verified, "SPECIALIST").andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("GOOGLE_ACCOUNT_ROLE_MISMATCH"));

		assertThat(account(email)).isEqualTo(before);
		assertThat(countForAccount("federated_identity", "account_id", before.id())).isZero();
		assertThat(countForAccount("refresh_session", "account_id", before.id())).isZero();
		assertThat(countForAccount("outbox_event", "aggregate_id", before.id())).isEqualTo(events);
	}

	@Test
	void conflictingRoleOnLinkedAccountCreatesNoAdditionalSession() throws Exception {
		googleReturns("code-linked-user", "sub-linked-user", "linked-user@example.com");
		google("code-linked-user").andExpect(status().isOk());
		var before = account("linked-user@example.com");
		var sessions = countForAccount("refresh_session", "account_id", before.id());

		google("code-linked-user", "SPECIALIST").andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("GOOGLE_ACCOUNT_ROLE_MISMATCH"));

		assertThat(account("linked-user@example.com")).isEqualTo(before);
		assertThat(linkedAccount("sub-linked-user")).isEqualTo(before.id());
		assertThat(countForAccount("refresh_session", "account_id", before.id())).isEqualTo(sessions);
	}

	@ParameterizedTest
	@ValueSource(strings = { "ADMIN", "UNKNOWN", "" })
	void googleCannotProvisionPrivilegedOrUnknownRoles(String actorType) throws Exception {
		google("invalid-role", actorType).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
	}

	@Test
	void pendingAccountIsActivatedAndItsUnprovenPasswordRemoved() throws Exception {
		register("pending@example.com", "google-pending-key-01");
		googleReturns("code-pending", "sub-pending", "pending@example.com");

		google("code-pending").andExpect(status().isOk());

		var account = account("pending@example.com");
		assertThat(account.status()).isEqualTo("ACTIVE");
		assertThat(account.passwordHash()).isNull();
		assertThat(jdbc.sql("""
				select count(*) from one_time_token
				where account_id = :id and purpose = 'VERIFY_EMAIL' and invalidated_at is null and consumed_at is null
				""").param("id", account.id()).query(Long.class).single()).isZero();
		login("pending@example.com", PASSWORD).andExpect(status().isUnauthorized());
	}

	@Test
	void disabledAccountCannotSignInWithGoogleAndIsNotLinked() throws Exception {
		register("disabled@example.com", "google-disabled-key-1");
		verify();
		jdbc.sql("update account set status = 'DISABLED' where email = 'disabled@example.com'").update();
		googleReturns("code-disabled", "sub-disabled", "disabled@example.com");

		google("code-disabled").andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
		assertThat(jdbc.sql("select count(*) from federated_identity where subject = 'sub-disabled'")
				.query(Long.class).single()).isZero();
	}

	@Test
	void googleFailuresAndInvalidRequestsCreateNoSession() throws Exception {
		when(googleTokens.exchange(eq("code-unverified"), any(), any()))
				.thenThrow(new GoogleSignInException(Reason.EMAIL_UNVERIFIED));
		when(googleTokens.exchange(eq("code-down"), any(), any()))
				.thenThrow(new GoogleSignInException(Reason.UNAVAILABLE));

		google("code-unverified").andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("GOOGLE_EMAIL_UNVERIFIED"));
		google("code-down").andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.code").value("GOOGLE_SIGN_IN_UNAVAILABLE"));
		mvc.perform(post("/api/v1/auth/google").contentType(MediaType.APPLICATION_JSON)
				.content("{\"code\":\"c\",\"codeVerifier\":\"short\",\"redirectUri\":\"http://localhost:3000/cb\"}"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
	}

	private void googleReturns(String code, String subject, String email) {
		when(googleTokens.exchange(eq(code), any(), any())).thenReturn(new GoogleIdentity(subject, email));
	}

	private ResultActions google(String code) throws Exception {
		return google(code, null);
	}

	private ResultActions google(String code, String actorType) throws Exception {
		var roleField = actorType == null ? "" : ",\"actorType\":\"" + actorType + "\"";
		return mvc.perform(post("/api/v1/auth/google").contentType(MediaType.APPLICATION_JSON)
				.content("{\"code\":\"" + code + "\",\"codeVerifier\":\"" + "v".repeat(43)
						+ "\",\"redirectUri\":\"http://localhost:3000/api/identity/google/callback\"" + roleField + "}"));
	}

	private ResultActions login(String email, String password) throws Exception {
		return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"));
	}

	private void register(String email, String idempotencyKey) throws Exception {
		register(email, idempotencyKey, "USER");
	}

	private void register(String email, String idempotencyKey, String actorType) throws Exception {
		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", idempotencyKey)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\",\"actorType\":\"" + actorType + "\"}"))
				.andExpect(status().isCreated());
	}

	private void verify() throws Exception {
		mvc.perform(post("/api/v1/auth/email-verifications").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + verificationCapture.challenge() + "\"}")).andExpect(status().isOk());
	}

	private AccountRow account(String email) {
		return jdbc.sql("""
				select id, status, role_code, password_hash, email_verified_at is not null as verified
				from account where email = :email
				""").param("email", email).query((rs, row) -> new AccountRow(rs.getObject("id", UUID.class),
				rs.getString("status"), rs.getString("role_code"), rs.getString("password_hash"),
				rs.getBoolean("verified"))).single();
	}

	private UUID linkedAccount(String subject) {
		return jdbc.sql("select account_id from federated_identity where provider = 'GOOGLE' and subject = :subject")
				.param("subject", subject).query(UUID.class).single();
	}

	private long countForAccount(String table, String column, UUID accountId) {
		return jdbc.sql("select count(*) from " + table + " where " + column + " = :id")
				.param("id", accountId).query(Long.class).single();
	}

	private record AccountRow(UUID id, String status, String role, String passwordHash, boolean verified) {
	}

}
