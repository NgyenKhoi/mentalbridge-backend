package com.mentalbridge.identity.authentication;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.mentalbridge.identity.account.AccountEntity;
import com.mentalbridge.identity.account.AccountRepository;
import com.mentalbridge.identity.account.RoleCode;
import com.mentalbridge.identity.credential.CredentialLifecyclePersistence;
import com.mentalbridge.identity.registration.OneTimeTokenEntity;
import com.mentalbridge.identity.registration.OneTimeTokenRepository;
import com.mentalbridge.identity.registration.OutboxEventRepository;
import com.mentalbridge.identity.registration.RegistrationPersistence;

class AccountLockOrderTests {

	private static final Instant NOW = Instant.parse("2026-12-28T00:00:00Z");
	private static final String HASH = "a".repeat(64);

	private final AccountRepository accounts = mock(AccountRepository.class);
	private final RefreshSessionRepository sessions = mock(RefreshSessionRepository.class);
	private final OneTimeTokenRepository tokens = mock(OneTimeTokenRepository.class);
	private final AuthenticationPersistence authentication = new AuthenticationPersistence(accounts, sessions,
			mock(FederatedIdentityRepository.class));
	private final AccountEntity account = AccountEntity.pending("member@example.test", "hash", RoleCode.USER, NOW);
	private final UUID accountId = account.id();

	@BeforeEach
	void existingAccount() {
		when(accounts.findByIdForUpdate(accountId)).thenReturn(Optional.of(account));
	}

	@Test
	void revokingAllSessionsLocksTheAccountFirst() {
		authentication.revokeAll(accountId, "LOGOUT_ALL", NOW);

		var order = inOrder(accounts, sessions);
		order.verify(accounts).findByIdForUpdate(accountId);
		order.verify(sessions).findActiveAccountSessionsForUpdate(accountId);
	}

	@Test
	void refreshLookupLocksTheAccountBeforeTheSession() {
		var session = RefreshSessionEntity.from(new AuthenticationPersistence.RefreshSession(UUID.randomUUID(),
				UUID.randomUUID(), accountId, HASH, null, NOW.plusSeconds(60), null, NOW));
		when(sessions.findAccountIdByTokenHash(HASH)).thenReturn(Optional.of(accountId));
		when(sessions.findByTokenHashForUpdate(HASH)).thenReturn(Optional.of(session));

		authentication.findRefreshForUpdate(HASH).orElseThrow();

		var order = inOrder(accounts, sessions);
		order.verify(accounts).findByIdForUpdate(accountId);
		order.verify(sessions).findByTokenHashForUpdate(HASH);
	}

	@Test
	void emailVerificationLocksTheAccountBeforeTheToken() {
		existingToken("VERIFY_EMAIL");

		new RegistrationPersistence(accounts, tokens, mock(OutboxEventRepository.class))
				.findVerificationByTokenHash(HASH).orElseThrow();

		var order = inOrder(accounts, tokens);
		order.verify(accounts).findByIdForUpdate(accountId);
		order.verify(tokens).findByTokenHashAndPurposeForUpdate(HASH, "VERIFY_EMAIL");
	}

	@Test
	void passwordResetLocksTheAccountBeforeTheToken() {
		account.activate(NOW);
		existingToken("RESET_PASSWORD");

		new CredentialLifecyclePersistence(accounts, tokens, sessions).resetPassword(HASH, "new-hash", NOW);

		var order = inOrder(accounts, tokens, sessions);
		order.verify(accounts).findByIdForUpdate(accountId);
		order.verify(tokens).findByTokenHashAndPurposeForUpdate(HASH, "RESET_PASSWORD");
		order.verify(sessions).findActiveAccountSessionsForUpdate(accountId);
	}

	private void existingToken(String purpose) {
		when(tokens.findAccountIdByTokenHashAndPurpose(HASH, purpose)).thenReturn(Optional.of(accountId));
		when(tokens.findByTokenHashAndPurposeForUpdate(HASH, purpose)).thenReturn(
				Optional.of(new OneTimeTokenEntity(accountId, purpose, HASH, NOW.plusSeconds(60), NOW)));
	}

}
