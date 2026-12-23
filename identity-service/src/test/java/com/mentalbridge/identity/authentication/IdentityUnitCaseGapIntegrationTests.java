package com.mentalbridge.identity.authentication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.identity.IdentityTestProperties;
import com.mentalbridge.identity.TestcontainersConfiguration;
import com.mentalbridge.identity.account.AccountRepository;
import com.mentalbridge.identity.account.AccountStatusAuthorizationService;
import com.mentalbridge.identity.account.RoleCode;
import com.mentalbridge.identity.credential.CredentialDeliveryRequested;
import com.mentalbridge.identity.registration.RegistrationRequested;
import com.mentalbridge.identity.registration.VerificationDelivery;

/** MB-1541: Report5 Unit Test UTCIDs for MB-001..MB-011 that had no automated test. */
@Import({ TestcontainersConfiguration.class, IdentityUnitCaseGapIntegrationTests.CaptureConfiguration.class })
@SpringBootTest
@AutoConfigureMockMvc
class IdentityUnitCaseGapIntegrationTests extends IdentityTestProperties {

	private static final String PASSWORD = "correct-horse-battery-staple";
	private static final String ELEVEN_CHARS = "short-pass1";

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired JwtTokenService tokens;
	@Autowired ObjectMapper objectMapper;
	@Autowired AccountRepository accounts;
	@Autowired ChallengeCapture capture;

	@MockitoBean VerificationDelivery verificationDelivery;

	/** Check account status against the real database instead of the shared always-active stub. */
	@BeforeEach
	@Override
	protected void defaultActiveAccountStatus() {
		var real = new AccountStatusAuthorizationService(accounts);
		when(accountStatusAuthorization.isActive(any())).thenAnswer(call -> real.isActive(call.getArgument(0)));
	}

	@BeforeEach
	void forgetCapturedChallenges() {
		capture.reset();
	}

	// MB-001 Register User

	@Test
	void mb001Utcid05RegisterUserWithInvalidEmailReturns400() throws Exception {
		register("not-an-email", PASSWORD, "USER").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
	}

	@Test
	void mb001Utcid06RegisterUserWithElevenCharacterPasswordReturns400() throws Exception {
		register(uniqueEmail("mb001-u06"), ELEVEN_CHARS, "USER").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
	}

	// MB-002 Register Specialist

	@Test
	void mb002Utcid05RegisterSpecialistWithInvalidEmailReturns400() throws Exception {
		register("specialist-at-example.com", PASSWORD, "SPECIALIST").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
	}

	@Test
	void mb002Utcid06RegisterSpecialistWithElevenCharacterPasswordReturns400() throws Exception {
		register(uniqueEmail("mb002-u06"), ELEVEN_CHARS, "SPECIALIST").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
	}

	// MB-003 Verify Email

	@Test
	void mb003Utcid03ExpiredVerificationChallengeReturns400InvalidChallenge() throws Exception {
		var email = uniqueEmail("mb003-u03");
		register(email, PASSWORD, "USER").andExpect(status().isCreated());
		var challenge = capture.verification();
		jdbc.sql("""
				update one_time_token set created_at = now() - interval '2 minutes', expires_at = now() - interval '1 minute'
				where purpose = 'VERIFY_EMAIL' and account_id = (select id from account where email = :email)
				""").param("email", email).update();

		mvc.perform(post("/api/v1/auth/email-verifications").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + challenge + "\"}"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"))
				.andExpect(jsonPath("$.title").value("Challenge is invalid"));
		assertThat(accountStatus(email)).isEqualTo("PENDING_EMAIL_VERIFICATION");
	}

	// MB-004 Resend Verification Email

	@Test
	void mb004Utcid03ResendForVerifiedAccountReturns202WithoutNewChallenge() throws Exception {
		var email = uniqueEmail("mb004-u03");
		registerAndVerify(email);
		var tokensBefore = verifyTokenCount(email);
		var outboxBefore = accountOutboxCount(email);

		resend(email).andExpect(status().isAccepted()).andExpect(content().string(""));

		assertThat(verifyTokenCount(email)).isEqualTo(tokensBefore);
		assertThat(accountOutboxCount(email)).isEqualTo(outboxBefore);
	}

	@Test
	void mb004Utcid04ResendWithInvalidEmailReturns400() throws Exception {
		resend("invalid-email-format").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
	}

	@Test
	void mb004Utcid05ResendWithEmailAt254CharacterBoundaryReturns202() throws Exception {
		// 64-char local part + '@' + 189-char domain (labels <= 63) = 254 characters.
		var email = "a".repeat(64) + "@" + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(57) + ".com";
		assertThat(email).hasSize(254);
		resend(email).andExpect(status().isAccepted()).andExpect(content().string(""));
	}

	// MB-005 Login

	@Test
	void mb005Utcid06LoginWith121CharacterDeviceLabelReturns400() throws Exception {
		var email = uniqueEmail("mb005-u06");
		registerAndVerify(email);
		mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email.toUpperCase(java.util.Locale.ROOT) + "\",\"password\":\"" + PASSWORD
						+ "\",\"deviceLabel\":\"" + "d".repeat(121) + "\"}"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
	}

	// MB-006 Reset Password

	@Test
	void mb006Utcid05ExpiredResetChallengeReturns400InvalidChallenge() throws Exception {
		var email = uniqueEmail("mb006-u05");
		var challenge = requestRecovery(email);
		jdbc.sql("""
				update one_time_token set created_at = now() - interval '2 minutes', expires_at = now() - interval '1 minute'
				where purpose = 'RESET_PASSWORD' and account_id = (select id from account where email = :email)
				""").param("email", email).update();

		resetPassword(challenge, "new-correct-horse-battery-staple").andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
		login(email, PASSWORD).andExpect(status().isOk());
	}

	@Test
	void mb006Utcid06ResetWithElevenCharacterPasswordReturns400() throws Exception {
		var email = uniqueEmail("mb006-u06");
		var challenge = requestRecovery(email);

		resetPassword(challenge, ELEVEN_CHARS).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
		login(email, PASSWORD).andExpect(status().isOk());
	}

	// MB-007 Change Password

	@Test
	void mb007Utcid03ChangePasswordWithoutBearerTokenReturns401AndKeepsCredential() throws Exception {
		var email = uniqueEmail("mb007-u03");
		registerAndVerify(email);
		var hashBefore = passwordHash(email);

		mvc.perform(put("/api/v1/account/password").contentType(MediaType.APPLICATION_JSON)
				.content("{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"new-correct-horse-battery-staple\"}"))
				.andExpect(status().isUnauthorized());
		assertThat(passwordHash(email)).isEqualTo(hashBefore);
	}

	@Test
	void mb007Utcid04ChangePasswordWithElevenCharacterNewPasswordReturns400() throws Exception {
		var email = uniqueEmail("mb007-u04");
		registerAndVerify(email);
		var accessToken = objectMapper.readTree(login(email, PASSWORD).andExpect(status().isOk()).andReturn()
				.getResponse().getContentAsString()).get("accessToken").asText();
		var hashBefore = passwordHash(email);

		mvc.perform(put("/api/v1/account/password").header("Authorization", "Bearer " + accessToken)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"currentPassword\":\"" + PASSWORD + "\",\"newPassword\":\"" + ELEVEN_CHARS + "\"}"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
		assertThat(passwordHash(email)).isEqualTo(hashBefore);
	}

	// MB-008 View Current Account (corrected: inactive accounts fail authentication, not 200/404)

	@Test
	void mb008Utcid02PreviouslyIssuedJwtForNewlyDisabledAccountReturns401InvalidToken() throws Exception {
		var accountId = insertAccount(uniqueEmail("mb008-u02"), RoleCode.USER);
		var bearer = bearer(accountId, RoleCode.USER);
		mvc.perform(get("/api/v1/account").header("Authorization", bearer)).andExpect(status().isOk());

		jdbc.sql("update account set status = 'DISABLED' where id = :id").param("id", accountId).update();

		mvc.perform(get("/api/v1/account").header("Authorization", bearer)).andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("invalid_token"));
	}

	@Test
	void mb008Utcid04JwtForDeletedAccountReturns401InvalidToken() throws Exception {
		var accountId = insertAccount(uniqueEmail("mb008-u04"), RoleCode.USER);
		jdbc.sql("update account set status = 'DELETED', deleted_at = now() where id = :id").param("id", accountId)
				.update();

		mvc.perform(get("/api/v1/account").header("Authorization", bearer(accountId, RoleCode.USER)))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("invalid_token"));
	}

	// MB-009 Search Accounts

	@Test
	void mb009Utcid06SearchAccountsWithoutBearerTokenReturns401() throws Exception {
		mvc.perform(get("/api/v1/admin/accounts")).andExpect(status().isUnauthorized());
	}

	// MB-010 View Account Detail

	@Test
	void mb010Utcid02AdminReadsUnknownAccountIdReturns404() throws Exception {
		var admin = adminBearer();
		mvc.perform(get("/api/v1/admin/accounts/{accountId}", UUID.randomUUID()).header("Authorization", admin))
				.andExpect(status().isNotFound());
	}

	@Test
	void mb010Utcid03AdminReadsMalformedAccountIdReturns400() throws Exception {
		var admin = adminBearer();
		mvc.perform(get("/api/v1/admin/accounts/{accountId}", "not-a-uuid").header("Authorization", admin))
				.andExpect(status().isBadRequest());
	}

	@Test
	void mb010Utcid04NonAdminReadsAnotherAccountReturns403() throws Exception {
		var target = insertAccount(uniqueEmail("mb010-u04-target"), RoleCode.USER);
		var user = bearer(insertAccount(uniqueEmail("mb010-u04-user"), RoleCode.USER), RoleCode.USER);
		mvc.perform(get("/api/v1/admin/accounts/{accountId}", target).header("Authorization", user))
				.andExpect(status().isForbidden());
	}

	@Test
	void mb010Utcid05ReadAccountDetailWithoutBearerTokenReturns401() throws Exception {
		var target = insertAccount(uniqueEmail("mb010-u05-target"), RoleCode.USER);
		mvc.perform(get("/api/v1/admin/accounts/{accountId}", target)).andExpect(status().isUnauthorized());
	}

	// MB-011 Change Account State

	@Test
	void mb011Utcid05NonAdminChangeStateReturns403AndLeavesAccountUnchanged() throws Exception {
		var target = insertAccount(uniqueEmail("mb011-u05-target"), RoleCode.USER);
		var specialist = bearer(insertAccount(uniqueEmail("mb011-u05-spec"), RoleCode.SPECIALIST), RoleCode.SPECIALIST);

		changeState(target, specialist).andExpect(status().isForbidden());
		assertAccountUnchanged(target);
	}

	@Test
	void mb011Utcid06ChangeStateWithoutBearerTokenReturns401AndLeavesAccountUnchanged() throws Exception {
		var target = insertAccount(uniqueEmail("mb011-u06-target"), RoleCode.USER);

		changeState(target, null).andExpect(status().isUnauthorized());
		assertAccountUnchanged(target);
	}

	private org.springframework.test.web.servlet.ResultActions register(String email, String password, String actorType)
			throws Exception {
		return mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", "mb1541-" + UUID.randomUUID())
				.contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email + "\",\"password\":\""
						+ password + "\",\"actorType\":\"" + actorType + "\"}"));
	}

	private void registerAndVerify(String email) throws Exception {
		register(email, PASSWORD, "USER").andExpect(status().isCreated());
		mvc.perform(post("/api/v1/auth/email-verifications").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + capture.verification() + "\"}")).andExpect(status().isOk());
	}

	private org.springframework.test.web.servlet.ResultActions resend(String email) throws Exception {
		return mvc.perform(post("/api/v1/auth/email-verification-requests").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"));
	}

	private String requestRecovery(String email) throws Exception {
		registerAndVerify(email);
		mvc.perform(post("/api/v1/auth/password-recovery-requests").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}")).andExpect(status().isAccepted());
		var challenge = capture.recovery();
		assertThat(challenge).isNotBlank();
		return challenge;
	}

	private org.springframework.test.web.servlet.ResultActions resetPassword(String challenge, String newPassword)
			throws Exception {
		return mvc.perform(post("/api/v1/auth/password-resets").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + challenge + "\",\"newPassword\":\"" + newPassword + "\"}"));
	}

	private org.springframework.test.web.servlet.ResultActions login(String email, String password) throws Exception {
		return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"));
	}

	private org.springframework.test.web.servlet.ResultActions changeState(UUID target, String authorization)
			throws Exception {
		var request = put("/api/v1/admin/accounts/{accountId}/state", target).header("If-Match", "\"0\"")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"status\":\"DISABLED\",\"reasonCode\":\"SAFETY_CONCERN\"}");
		if (authorization != null) {
			request.header("Authorization", authorization);
		}
		return mvc.perform(request);
	}

	private void assertAccountUnchanged(UUID accountId) {
		var row = jdbc.sql("select status, version from account where id = :id").param("id", accountId).query()
				.singleRow();
		assertThat(row.get("status")).isEqualTo("ACTIVE");
		assertThat(((Number) row.get("version")).longValue()).isZero();
	}

	private UUID insertAccount(String email, RoleCode role) {
		return jdbc.sql("""
				insert into account (email, password_hash, role_code, status, email_verified_at)
				values (:email, 'bcrypt-test-hash', :role, 'ACTIVE', now()) returning id
				""").param("email", email).param("role", role.name()).query(UUID.class).single();
	}

	private String bearer(UUID accountId, RoleCode role) {
		return "Bearer " + tokens.issue(accountId, role, Instant.now()).value();
	}

	/** ux_account_single_admin allows one ADMIN of any status: reuse it, reactivated, when present. */
	private String adminBearer() {
		var adminId = jdbc.sql("update account set status = 'ACTIVE' where role_code = 'ADMIN' returning id")
				.query(UUID.class).optional()
				.orElseGet(() -> insertAccount(uniqueEmail("mb1541-admin"), RoleCode.ADMIN));
		return bearer(adminId, RoleCode.ADMIN);
	}

	private String accountStatus(String email) {
		return jdbc.sql("select status from account where email = :email").param("email", email).query(String.class)
				.single();
	}

	private String passwordHash(String email) {
		return jdbc.sql("select password_hash from account where email = :email").param("email", email)
				.query(String.class).single();
	}

	private long verifyTokenCount(String email) {
		return jdbc.sql("""
				select count(*) from one_time_token
				where purpose = 'VERIFY_EMAIL' and account_id = (select id from account where email = :email)
				""").param("email", email).query(Long.class).single();
	}

	private long accountOutboxCount(String email) {
		return jdbc.sql("""
				select count(*) from outbox_event
				where aggregate_id = (select id from account where email = :email)
				""").param("email", email).query(Long.class).single();
	}

	private static String uniqueEmail(String prefix) {
		return prefix + "-" + UUID.randomUUID() + "@example.test";
	}

	static class ChallengeCapture {
		private final AtomicReference<String> verification = new AtomicReference<>();
		private final AtomicReference<String> recovery = new AtomicReference<>();

		@EventListener
		void capture(RegistrationRequested requested) {
			verification.set(requested.challenge());
		}

		@EventListener
		void capture(CredentialDeliveryRequested requested) {
			if (requested.purpose() == CredentialDeliveryRequested.Purpose.VERIFY_EMAIL) {
				verification.set(requested.challenge());
			}
			else {
				recovery.set(requested.challenge());
			}
		}

		String verification() {
			return verification.get();
		}

		String recovery() {
			return recovery.get();
		}

		void reset() {
			verification.set(null);
			recovery.set(null);
		}
	}

	static class CaptureConfiguration {
		@Bean
		ChallengeCapture challengeCapture() {
			return new ChallengeCapture();
		}
	}
}
