package com.mentalbridge.identity.authentication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.identity.IdentityTestProperties;
import com.mentalbridge.identity.TestcontainersConfiguration;
import com.mentalbridge.identity.idempotency.IdempotencyRecordCleanup;
import com.mentalbridge.identity.registration.OutboxRelayPersistence;
import com.mentalbridge.identity.registration.RegistrationRequested;
import com.mentalbridge.identity.registration.VerificationDelivery;
import com.mentalbridge.identity.credential.CredentialDeliveryRequested;
import com.mentalbridge.identity.retention.AdminRetentionGovernanceService;
import com.mentalbridge.identity.retention.DeletionEscalationState;
import com.mentalbridge.identity.retention.DeletionFactStatus;
import com.mentalbridge.identity.retention.DeletionHoldType;
import com.mentalbridge.identity.retention.DeletionOwnerFactEntity;
import com.mentalbridge.identity.retention.DeletionRequestEntity;
import com.mentalbridge.identity.retention.DeletionRequestRepository;
import com.mentalbridge.identity.retention.DeletionRequestStatus;
import com.mentalbridge.identity.retention.RetentionOwnerService;

@Import({ TestcontainersConfiguration.class, IdentitySessionFlowIntegrationTests.CaptureConfiguration.class })
@SpringBootTest
@AutoConfigureMockMvc
class IdentitySessionFlowIntegrationTests extends IdentityTestProperties {

	private static final Set<String> IMPLEMENTED_OPERATIONS = Set.of(
			"GET /api/v1/admin/product-journey-metrics",
			"POST /api/v1/auth/registrations",
			"POST /api/v1/auth/email-verifications",
			"POST /api/v1/auth/email-verification-requests",
			"POST /api/v1/auth/login",
			"POST /api/v1/auth/google",
			"POST /api/v1/auth/refresh",
			"POST /api/v1/auth/logout",
			"POST /api/v1/auth/logout-all",
			"POST /api/v1/auth/password-recovery-requests",
			"POST /api/v1/auth/password-resets",
			"PUT /api/v1/account/password",
			"GET /api/v1/account",
			"GET /api/v1/admin/accounts",
			"GET /api/v1/admin/accounts/summary",
			"GET /api/v1/admin/accounts/{accountId}",
			"PUT /api/v1/admin/accounts/{accountId}/state",
			"GET /api/v1/admin/audit-events",
			"GET /api/v1/admin/audit-events/export",
			"GET /api/v1/admin/platform-reports/catalogue",
			"GET /api/v1/admin/platform-reports",
			"POST /api/v1/admin/platform-reports",
			"POST /api/v1/admin/platform-reports/{reportId}/retries",
			"GET /api/v1/admin/platform-reports/{reportId}/artifact",
			"GET /api/v1/admin/platform-report-schedules",
			"POST /api/v1/admin/platform-report-schedules",
			"PUT /api/v1/admin/platform-report-schedules/{scheduleId}",
			"DELETE /api/v1/admin/platform-report-schedules/{scheduleId}",
			"GET /api/v1/admin/retention/policies",
			"POST /api/v1/admin/retention/policies/{policyId}/sweep",
			"GET /api/v1/admin/retention/deletions",
			"POST /api/v1/admin/retention/deletions/{requestId}/retry",
			"POST /api/v1/admin/retention/deletions/{requestId}/holds",
			"DELETE /api/v1/admin/retention/deletions/{requestId}/holds");

	@Autowired
	private MockMvc mvc;

	@Autowired
	private ObjectMapper objectMapper;

	@Autowired
	private VerificationCapture verificationCapture;

	@MockitoBean
	private VerificationDelivery verificationDelivery;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private IdempotencyRecordCleanup idempotencyCleanup;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private RefreshSessionService refreshSessions;

	@Autowired
	private LogoutService logoutService;

	@Autowired
	private OutboxRelayPersistence outboxRelayPersistence;

	@Autowired
	private DeletionRequestRepository deletionRequests;

	@Autowired
	private AdminRetentionGovernanceService retentionGovernance;

	@Autowired
	@Qualifier("requestMappingHandlerMapping")
	private RequestMappingHandlerMapping handlerMapping;

	@Test
	void healthProbeIsPublic() throws Exception {
		mvc.perform(get("/actuator/health")).andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("UP"));
	}

	@Test
	void registrationVerificationLoginRefreshReplayAndLogoutFormOneSecureFlow() throws Exception {
		var registrationBody = """
				{"email":"flow@example.com","password":"correct-horse-battery-staple","actorType":"USER"}
				""";
		var firstRegistration = mvc.perform(post("/api/v1/auth/registrations")
				.header("Idempotency-Key", "registration-flow-0001").contentType(MediaType.APPLICATION_JSON)
				.content(registrationBody)).andExpect(status().isCreated()).andReturn();
		var firstAccountId = json(firstRegistration.getResponse().getContentAsString()).get("accountId").asText();
		assertThat(outboxRelayPersistence.claimBatch()).anySatisfy(event -> {
			assertThat(event.aggregateId().toString()).isEqualTo(firstAccountId);
			assertThat(event.messageType()).isEqualTo("identity.account.registered");
			assertThat(event.payload().get("actorType")).isEqualTo("USER");
		});

		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", "registration-flow-0001")
				.contentType(MediaType.APPLICATION_JSON).content(registrationBody)).andExpect(status().isCreated())
				.andExpect(jsonPath("$.accountId").value(firstAccountId));

		var challenge = verificationCapture.challenge();
		assertThat(challenge).isNotBlank();
		mvc.perform(post("/api/v1/auth/email-verifications").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + challenge + "\"}"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
		var activationFact = jdbc.sql("""
				select payload::text from outbox_event
				where aggregate_id = cast(:accountId as uuid)
				  and message_type = 'identity.user-notification.fact'
				""").param("accountId", firstAccountId).query(String.class).single();
		var activationPayload = json(activationFact);
		assertThat(activationPayload.get("recipientId").asText()).isEqualTo(firstAccountId);
		assertThat(activationPayload.get("actorType").asText()).isEqualTo("USER");
		assertThat(activationPayload.get("factType").asText()).isEqualTo("ACCOUNT_ACTIVATED");
		assertThat(activationPayload.has("email")).isFalse();

		var login = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("""
						{"email":"FLOW@example.com","password":"correct-horse-battery-staple","deviceLabel":"integration-test"}
						""")).andExpect(status().isOk()).andExpect(jsonPath("$.tokenType").value("Bearer"))
				.andReturn();
		var loginTokens = json(login.getResponse().getContentAsString());

		mvc.perform(get("/api/v1/account").header("Authorization", "Bearer " + loginTokens.get("accessToken").asText()))
				.andExpect(status().isOk()).andExpect(jsonPath("$.accountId").value(firstAccountId))
				.andExpect(jsonPath("$.roles[0]").value("USER"));

		var refreshBody = "{\"refreshToken\":\"" + loginTokens.get("refreshToken").asText() + "\"}";
		var firstRefresh = mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-flow-000001")
				.contentType(MediaType.APPLICATION_JSON).content(refreshBody)).andExpect(status().isOk()).andReturn();
		var rotatedTokens = json(firstRefresh.getResponse().getContentAsString());

		mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-flow-000001")
				.contentType(MediaType.APPLICATION_JSON).content(refreshBody)).andExpect(status().isOk())
				.andExpect(jsonPath("$.refreshToken").value(rotatedTokens.get("refreshToken").asText()));

		mvc.perform(post("/api/v1/auth/logout")
				.header("Authorization", "Bearer " + rotatedTokens.get("accessToken").asText())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + rotatedTokens.get("refreshToken").asText() + "\"}"))
				.andExpect(status().isNoContent());

		mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-after-logout")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + rotatedTokens.get("refreshToken").asText() + "\"}"))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_SESSION"));
	}

	@Test
	void refreshReplayRevokesTheRotatedSessionFamily() throws Exception {
		var tokens = registerVerifyAndLogin("replay@example.com", "registration-replay-01");
		var originalRefreshBody = "{\"refreshToken\":\"" + tokens.get("refreshToken").asText() + "\"}";
		var rotation = mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-replay-good")
				.contentType(MediaType.APPLICATION_JSON).content(originalRefreshBody)).andExpect(status().isOk())
				.andReturn();
		var successor = json(rotation.getResponse().getContentAsString());

		mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-replay-attack")
				.contentType(MediaType.APPLICATION_JSON).content(originalRefreshBody)).andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("INVALID_SESSION"));

		mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-replay-successor")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + successor.get("refreshToken").asText() + "\"}"))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_SESSION"));
	}

	@Test
	void authenticationAndAuthorizationFailuresArePrivacySafe() throws Exception {
		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", "registration-unverified")
				.contentType(MediaType.APPLICATION_JSON).content("""
						{"email":"unverified@example.com","password":"correct-horse-battery-staple","actorType":"USER"}
						""")).andExpect(status().isCreated());

		mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content("""
				{"email":"unverified@example.com","password":"correct-horse-battery-staple"}
				""")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
		var unknownAccountFailure = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content("""
				{"email":"unknown@example.com","password":"correct-horse-battery-staple"}
				"""))
				.andExpect(status().isUnauthorized())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
				.andExpect(jsonPath("$.type").isNotEmpty())
				.andExpect(jsonPath("$.title").isNotEmpty())
				.andExpect(jsonPath("$.status").value(401))
				.andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"))
				.andExpect(jsonPath("$.correlationId").isNotEmpty())
				.andReturn();
		assertThat(unknownAccountFailure.getResponse().getContentAsString())
				.doesNotContain("unknown@example.com", "correct-horse-battery-staple");
		mvc.perform(get("/api/v1/account")).andExpect(status().isUnauthorized());

		var tokens = registerVerifyAndLogin("ordinary-user@example.com", "registration-authz-01");
		mvc.perform(get("/api/v1/admin/accounts").header("Authorization", "Bearer " + tokens.get("accessToken").asText()))
				.andExpect(status().isForbidden());
	}

	@Test
	void idempotencyKeyCannotBeReusedForDifferentRegistrationInput() throws Exception {
		var key = "registration-conflict-key";
		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", key)
				.contentType(MediaType.APPLICATION_JSON).content("""
						{"email":"first@example.com","password":"correct-horse-battery-staple","actorType":"USER"}
						""")).andExpect(status().isCreated());
		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", key)
				.contentType(MediaType.APPLICATION_JSON).content("""
						{"email":"second@example.com","password":"correct-horse-battery-staple","actorType":"USER"}
						""")).andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
	}

	@Test
	void publicRegistrationRejectsTheDedicatedAdministratorRole() throws Exception {
		var initialOutboxCount = jdbc.sql("select count(*) from outbox_event").query(Long.class).single();
		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", "registration-admin-denied")
				.contentType(MediaType.APPLICATION_JSON).content("""
						{"email":"admin-candidate@example.com","password":"correct-horse-battery-staple","actorType":"ADMIN"}
						"""))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", "registration-owner-denied")
				.contentType(MediaType.APPLICATION_JSON).content("""
						{"email":"owner-candidate@example.com","password":"correct-horse-battery-staple","actorType":"OWNER"}
						"""))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

		var accountCount = jdbc.sql("""
				select count(*) from account
				where email in ('admin-candidate@example.com', 'owner-candidate@example.com')
				""")
				.query(Long.class).single();
		assertThat(accountCount).isZero();
		assertThat(jdbc.sql("select count(*) from outbox_event").query(Long.class).single())
				.isEqualTo(initialOutboxCount);
	}

	@Test
	void repeatedCredentialFailuresLockTheAccountWithoutChangingThePublicError() throws Exception {
		var email = "locked-user@example.com";
		registerAndVerify(email, "registration-lockout-01");

		for (var attempt = 0; attempt < 5; attempt++) {
			mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
					.content("{\"email\":\"" + email + "\",\"password\":\"definitely-wrong-password\"}"))
					.andExpect(status().isUnauthorized())
					.andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
		}

		var lockState = jdbc.sql("""
				select failed_login_count, locked_until > now() as locked
				from account where email = :email
				""").param("email", email).query((row, metadata) -> List.of(row.getInt(1), row.getBoolean(2))).single();
		assertThat(lockState).containsExactly(5, true);
		mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email
						+ "\",\"password\":\"correct-horse-battery-staple\"}"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
	}

	@Test
	void deletionRetryCommitsSoftDeletionAndBlocksExistingCredentials() throws Exception {
		var email = "mb777-" + UUID.randomUUID() + "@example.test";
		var tokens = registerVerifyAndLogin(email, "mb777-register-" + UUID.randomUUID());
		var accountId = jdbc.sql("select id from account where email = :email")
				.param("email", email).query(UUID.class).single();
		var originalHash = jdbc.sql("select password_hash from account where id = :id")
				.param("id", accountId).query(String.class).single();
		mvc.perform(post("/api/v1/auth/password-recovery-requests").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"))
				.andExpect(status().isAccepted());
		var priorChallenge = verificationCapture.recoveryChallenge();
		assertThat(priorChallenge).isNotBlank();
		var before = Instant.now();
		var request = new DeletionRequestEntity(UUID.randomUUID(), accountId, "a".repeat(64),
				DeletionRequestStatus.PENDING, DeletionHoldType.NONE, null, 0, 3,
				DeletionEscalationState.NONE, null, before, before.minusSeconds(1), null, null, before, before);
		request.addOwnerFact(new DeletionOwnerFactEntity(UUID.randomUUID(), request, RetentionOwnerService.IDENTITY,
				DeletionFactStatus.PENDING, null, null, null, before));
		deletionRequests.saveAndFlush(request);
		retentionGovernance.retryDeletion(request.id(), null, UUID.randomUUID());
		var after = Instant.now();
		var row = jdbc.sql("select status, email, password_hash, deleted_at, updated_at from account where id = :id")
				.param("id", accountId).query((rs, n) -> new Object[] { rs.getString(1), rs.getString(2),
						rs.getString(3), rs.getTimestamp(4).toInstant(), rs.getTimestamp(5).toInstant() }).single();
		assertThat(row[0]).isEqualTo("DELETED");
		assertThat(row[1]).isEqualTo(email);
		assertThat(row[2]).isEqualTo(originalHash);
		assertThat((Instant) row[3]).isBetween(before.minusSeconds(1), after.plusSeconds(1));
		assertThat(row[4]).isEqualTo(row[3]);
		assertThat(jdbc.sql("select count(*) from refresh_session where account_id = :id and revoked_at is not null and revoke_reason = 'ACCOUNT_DELETED'")
				.param("id", accountId).query(Long.class).single()).isEqualTo(1);
		assertLoginRejected(email, "correct-horse-battery-staple");
		assertRefreshRejected(tokens.get("refreshToken").asText(), "mb777-refresh-" + UUID.randomUUID());
		var recoveryCount = jdbc.sql("select count(*) from one_time_token where account_id = :id and purpose = 'RESET_PASSWORD'")
				.param("id", accountId).query(Long.class).single();
		mvc.perform(post("/api/v1/auth/password-recovery-requests").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"))
				.andExpect(status().isAccepted());
		assertThat(jdbc.sql("select count(*) from one_time_token where account_id = :id and purpose = 'RESET_PASSWORD'")
				.param("id", accountId).query(Long.class).single()).isEqualTo(recoveryCount);
		mvc.perform(post("/api/v1/auth/password-resets").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + priorChallenge + "\",\"newPassword\":\"new-correct-horse-battery-staple\"}"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", "mb777-reregister-" + UUID.randomUUID())
				.contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email.toUpperCase(java.util.Locale.ROOT)
						+ "\",\"password\":\"correct-horse-battery-staple\",\"actorType\":\"USER\"}"))
				.andExpect(status().isConflict());
		assertThat(jdbc.sql("select count(*) from account where email = :email")
				.param("email", email).query(Long.class).single()).isOne();
	}

	@Test
	void inactiveAccountCannotLoginOrRefresh() throws Exception {
		var email = "disabled-user@example.com";
		var tokens = registerVerifyAndLogin(email, "registration-disabled-01");
		jdbc.sql("update account set status = 'DISABLED' where email = :email").param("email", email).update();

		mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email
						+ "\",\"password\":\"correct-horse-battery-staple\"}"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
		mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-disabled-account")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + tokens.get("refreshToken").asText() + "\"}"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("INVALID_SESSION"));
	}

	@Test
	void concurrentRefreshUseAllowsOnlyOneRotationAndRevokesItsFamily() throws Exception {
		var tokens = registerVerifyAndLogin("concurrent-refresh@example.com", "registration-concurrent-01");
		var body = "{\"refreshToken\":\"" + tokens.get("refreshToken").asText() + "\"}";
		var ready = new CountDownLatch(2);
		var start = new CountDownLatch(1);
		var executor = Executors.newFixedThreadPool(2);
		try {
			var first = executor.submit(() -> refreshAfterSignal(body, "refresh-concurrent-first", ready, start));
			var second = executor.submit(() -> refreshAfterSignal(body, "refresh-concurrent-second", ready, start));
			assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
			start.countDown();
			var results = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));

			assertThat(results).extracting(result -> result.getResponse().getStatus())
					.containsExactlyInAnyOrder(200, 401);
			var successfulRotation = results.stream()
					.filter(result -> result.getResponse().getStatus() == 200)
					.findFirst().orElseThrow();
			var successor = json(successfulRotation.getResponse().getContentAsString());
			mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-concurrent-successor")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"refreshToken\":\"" + successor.get("refreshToken").asText() + "\"}"))
					.andExpect(status().isUnauthorized())
					.andExpect(jsonPath("$.code").value("INVALID_SESSION"));
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void expiredIdempotencyRecordsAreDeletedAndCurrentOnesStay() throws Exception {
		var tokens = registerVerifyAndLogin("idempotency-expiry@example.com", "registration-idempotency-expiry");
		var refreshed = json(mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-key-expired")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + tokens.get("refreshToken").asText() + "\"}"))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
		mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-key-current")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + refreshed.get("refreshToken").asText() + "\"}"))
				.andExpect(status().isOk());
		jdbc.sql("""
				update idempotency_record set created_at = now() - interval '2 hours', expires_at = now() - interval '1 hour'
				where idempotency_key = 'refresh-key-expired'
				""").update();

		idempotencyCleanup.deleteExpired();

		assertThat(jdbc.sql("select idempotency_key from idempotency_record where idempotency_key like 'refresh-key-%'")
				.query(String.class).list()).containsExactly("refresh-key-current");
	}

	@Test
	void logoutAllIsIdempotentAndRevokesExistingRefreshSessions() throws Exception {
		var tokens = registerVerifyAndLogin("logout-all@example.com", "registration-logout-all-01");
		var authorization = "Bearer " + tokens.get("accessToken").asText();

		mvc.perform(post("/api/v1/auth/logout-all").header("Authorization", authorization))
				.andExpect(status().isNoContent());
		mvc.perform(post("/api/v1/auth/logout-all").header("Authorization", authorization))
				.andExpect(status().isNoContent());
		mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", "refresh-after-logout-all")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"refreshToken\":\"" + tokens.get("refreshToken").asText() + "\"}"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("INVALID_SESSION"));
	}

	@Test
	void logoutAllConcurrentWithRefreshLeavesNoActiveSession() throws Exception {
		var email = "logout-all-race@example.com";
		var refreshToken = registerVerifyAndLogin(email, "registration-logout-race-01").get("refreshToken").asText();
		var accountId = jdbc.sql("select id from account where email = :email").param("email", email)
				.query(UUID.class).single();
		var executor = Executors.newSingleThreadExecutor();
		try {
			var logout = new TransactionTemplate(transactionManager).execute(status -> {
				refreshSessions.refresh(refreshToken, "refresh-logout-race-01");
				var pending = executor.submit(() -> logoutService.logoutAll(accountId));
				awaitLockWait();
				return pending;
			});
			logout.get(30, TimeUnit.SECONDS);
		}
		finally {
			executor.shutdownNow();
		}

		assertThat(jdbc.sql("select count(*) from refresh_session where account_id = :id and revoked_at is null")
				.param("id", accountId).query(Long.class).single()).isZero();
	}

	@Test
	void verificationResendRecoveryResetAndPasswordChangeCompleteTheCredentialLifecycle() throws Exception {
		var email = "credential-lifecycle@example.com";
		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", "credential-lifecycle-register")
				.contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email
						+ "\",\"password\":\"correct-horse-battery-staple\",\"actorType\":\"USER\"}"))
				.andExpect(status().isCreated());
		var originalVerification = verificationCapture.challenge();

		mvc.perform(post("/api/v1/auth/email-verification-requests").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"))
				.andExpect(status().isAccepted()).andExpect(content().string(""));
		var replacementVerification = verificationCapture.challenge();
		assertThat(replacementVerification).isNotEqualTo(originalVerification);

		mvc.perform(post("/api/v1/auth/email-verifications").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + originalVerification + "\"}"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
		mvc.perform(post("/api/v1/auth/email-verifications").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + replacementVerification + "\"}"))
				.andExpect(status().isOk());
		mvc.perform(post("/api/v1/auth/email-verifications").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + replacementVerification + "\"}"))
				.andExpect(status().isOk());

		var originalSession = login(email, "correct-horse-battery-staple");
		mvc.perform(post("/api/v1/auth/password-recovery-requests").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"))
				.andExpect(status().isAccepted()).andExpect(content().string(""));
		var recoveryChallenge = verificationCapture.recoveryChallenge();
		assertThat(recoveryChallenge).isNotBlank();

		mvc.perform(post("/api/v1/auth/email-verifications").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + recoveryChallenge + "\"}"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
		mvc.perform(post("/api/v1/auth/password-resets").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + recoveryChallenge
						+ "\",\"newPassword\":\"new-correct-horse-battery-staple\"}"))
				.andExpect(status().isNoContent());
		mvc.perform(post("/api/v1/auth/password-resets").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + recoveryChallenge
						+ "\",\"newPassword\":\"another-correct-horse-password\"}"))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CHALLENGE"));
		assertRefreshRejected(originalSession.get("refreshToken").asText(), "refresh-after-password-reset");
		assertLoginRejected(email, "correct-horse-battery-staple");

		var resetSession = login(email, "new-correct-horse-battery-staple");
		mvc.perform(put("/api/v1/account/password")
				.header("Authorization", "Bearer " + resetSession.get("accessToken").asText())
				.contentType(MediaType.APPLICATION_JSON).content("""
						{"currentPassword":"new-correct-horse-battery-staple","newPassword":"final-correct-horse-battery-staple"}
						"""))
				.andExpect(status().isNoContent());
		assertRefreshRejected(resetSession.get("refreshToken").asText(), "refresh-after-password-change");
		assertLoginRejected(email, "new-correct-horse-battery-staple");
		login(email, "final-correct-horse-battery-staple");
	}

	@Test
	void genericCredentialRequestsDoNotRevealAccountEligibility() throws Exception {
		var pendingEmail = "generic-pending@example.com";
		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", "generic-pending-register")
				.contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + pendingEmail
						+ "\",\"password\":\"correct-horse-battery-staple\",\"actorType\":\"USER\"}"))
				.andExpect(status().isCreated());

		for (var email : List.of(pendingEmail, "unknown-credential-account@example.com")) {
			mvc.perform(post("/api/v1/auth/email-verification-requests").contentType(MediaType.APPLICATION_JSON)
					.content("{\"email\":\"" + email + "\"}"))
					.andExpect(status().isAccepted()).andExpect(content().string(""));
		}

		mvc.perform(post("/api/v1/auth/password-recovery-requests").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + pendingEmail + "\"}"))
				.andExpect(status().isAccepted()).andExpect(content().string(""));
		assertThat(jdbc.sql("""
				select count(*) from one_time_token token
				join account on account.id = token.account_id
				where account.email = :email and token.purpose = 'RESET_PASSWORD'
				""").param("email", pendingEmail).query(Long.class).single()).isZero();
	}

	@Test
	void runtimeHandlersExactlyMatchTheImplementedOpenApiOperations() {
		var operations = handlerMapping.getHandlerMethods().keySet().stream()
				.flatMap(mapping -> mapping.getPatternValues().stream()
						.flatMap(path -> mapping.getMethodsCondition().getMethods().stream()
								.map(method -> method.name() + " " + path)))
				.filter(operation -> operation.contains(" /api/v1/"))
				.collect(java.util.stream.Collectors.toSet());

		assertThat(operations).isEqualTo(IMPLEMENTED_OPERATIONS);
	}

	private JsonNode registerVerifyAndLogin(String email, String idempotencyKey) throws Exception {
		registerAndVerify(email, idempotencyKey);
		var login = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email
						+ "\",\"password\":\"correct-horse-battery-staple\"}"))
				.andExpect(status().isOk()).andReturn();
		return json(login.getResponse().getContentAsString());
	}

	private JsonNode login(String email, String password) throws Exception {
		var result = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
				.andExpect(status().isOk()).andReturn();
		return json(result.getResponse().getContentAsString());
	}

	private void assertLoginRejected(String email, String password) throws Exception {
		mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
	}

	private void assertRefreshRejected(String refreshToken, String idempotencyKey) throws Exception {
		mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", idempotencyKey)
				.contentType(MediaType.APPLICATION_JSON).content("{\"refreshToken\":\"" + refreshToken + "\"}"))
				.andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_SESSION"));
	}

	private void registerAndVerify(String email, String idempotencyKey) throws Exception {
		mvc.perform(post("/api/v1/auth/registrations").header("Idempotency-Key", idempotencyKey)
				.contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"" + email
						+ "\",\"password\":\"correct-horse-battery-staple\",\"actorType\":\"USER\"}"))
				.andExpect(status().isCreated());
		mvc.perform(post("/api/v1/auth/email-verifications").contentType(MediaType.APPLICATION_JSON)
				.content("{\"challenge\":\"" + verificationCapture.challenge() + "\"}"))
				.andExpect(status().isOk());
	}

	private MvcResult refreshAfterSignal(String body, String idempotencyKey, CountDownLatch ready,
			CountDownLatch start) throws Exception {
		ready.countDown();
		if (!start.await(10, TimeUnit.SECONDS)) {
			throw new IllegalStateException("Concurrent refresh start signal timed out");
		}
		return mvc.perform(post("/api/v1/auth/refresh").header("Idempotency-Key", idempotencyKey)
				.contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
	}

	private void awaitLockWait() {
		var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (jdbc.sql("select count(*) from pg_locks where not granted").query(Long.class).single() == 0) {
			if (System.nanoTime() > deadline) {
				throw new IllegalStateException("Logout-all never waited for the refresh transaction");
			}
			java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
		}
	}

	private JsonNode json(String value) throws Exception {
		return objectMapper.readTree(value);
	}

	static class VerificationCapture {
		private final AtomicReference<String> challenge = new AtomicReference<>();
		private final AtomicReference<String> recoveryChallenge = new AtomicReference<>();

		@EventListener
		void capture(RegistrationRequested requested) {
			challenge.set(requested.challenge());
		}

		@EventListener
		void capture(CredentialDeliveryRequested requested) {
			if (requested.purpose() == CredentialDeliveryRequested.Purpose.VERIFY_EMAIL) {
				challenge.set(requested.challenge());
			}
			else {
				recoveryChallenge.set(requested.challenge());
			}
		}

		String challenge() {
			return challenge.get();
		}

		String recoveryChallenge() {
			return recoveryChallenge.get();
		}
	}

	static class CaptureConfiguration {
		@Bean
		VerificationCapture verificationCapture() {
			return new VerificationCapture();
		}
	}

}
