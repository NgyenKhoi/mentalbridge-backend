package com.mentalbridge.identity.registration;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Repository;

import com.mentalbridge.identity.account.AccountEntity;
import com.mentalbridge.identity.account.AccountRepository;
import com.mentalbridge.identity.account.AccountStatus;
import com.mentalbridge.identity.account.RoleCode;

@Repository
public class RegistrationPersistence {

	private final AccountRepository accounts;
	private final OneTimeTokenRepository tokens;
	private final OutboxEventRepository outbox;

	public RegistrationPersistence(AccountRepository accounts, OneTimeTokenRepository tokens,
			OutboxEventRepository outbox) {
		this.accounts = accounts;
		this.tokens = tokens;
		this.outbox = outbox;
	}

	public RegistrationRecord create(String normalizedEmail, String passwordHash, RoleCode role, String tokenHash,
			Instant tokenExpiresAt, UUID correlationId, Instant now) {
		var account = accounts.save(AccountEntity.pending(normalizedEmail, passwordHash, role, now));
		tokens.save(new OneTimeTokenEntity(account.id(), "VERIFY_EMAIL", tokenHash, tokenExpiresAt, now));
		publishRegistered(account, correlationId, now);
		return new RegistrationRecord(account.id(), account.status(), account.createdAt());
	}

	/** Creates a passwordless public account whose email an identity provider has already verified. */
	public AccountEntity createVerified(String normalizedEmail, RoleCode role, UUID correlationId, Instant now) {
		var account = accounts.saveAndFlush(AccountEntity.pending(normalizedEmail, null, role, now));
		publishRegistered(account, correlationId, now);
		activateAndPublish(account, correlationId, now);
		return account;
	}

	/** Activates a pending account whose email an identity provider has verified. */
	public void activateByProvider(AccountEntity account, UUID correlationId, Instant now) {
		// The pending password was never proven by the mailbox owner; drop it so a pre-registered
		// password cannot take over the account the provider-verified owner now uses.
		tokens.findActiveForUpdate(account.id(), "VERIFY_EMAIL").forEach(token -> token.invalidate(now));
		account.replacePassword(null, now);
		activateAndPublish(account, correlationId, now);
	}

	private void publishRegistered(AccountEntity account, UUID correlationId, Instant now) {
		outbox.save(new OutboxEventEntity("identity.account.registered", account.id(), account.version(), correlationId,
				Map.of("accountId", account.id().toString(), "actorType", account.role().name(), "status",
						account.status().name()),
				now));
	}

	public Optional<VerificationRecord> findVerificationByTokenHash(String tokenHash) {
		return tokens.findAccountIdByTokenHashAndPurpose(tokenHash, "VERIFY_EMAIL").flatMap(accountId -> {
			var account = accounts.findByIdForUpdate(accountId)
					.orElseThrow(InvalidVerificationChallengeException::new);
			return tokens.findByTokenHashAndPurposeForUpdate(tokenHash, "VERIFY_EMAIL")
					.map(token -> new VerificationRecord(token.id(), account.id(), account.status(), account.role(),
							token.expiresAt(), token.consumedAt(), token.invalidatedAt()));
		});
	}

	public void activate(UUID accountId, UUID tokenId, UUID correlationId, Instant verifiedAt) {
		var token = tokens.findById(tokenId).orElseThrow(InvalidVerificationChallengeException::new);
		if (token.consumedAt() != null || token.invalidatedAt() != null || !token.expiresAt().isAfter(verifiedAt)) {
			throw new InvalidVerificationChallengeException();
		}
		var account = accounts.findByIdForUpdate(accountId).filter(existing -> existing.status() == AccountStatus.PENDING_EMAIL_VERIFICATION)
				.orElseThrow(InvalidVerificationChallengeException::new);
		token.consume(verifiedAt);
		activateAndPublish(account, correlationId, verifiedAt);
	}

	private void activateAndPublish(AccountEntity account, UUID correlationId, Instant verifiedAt) {
		account.activate(verifiedAt);
		accounts.flush();
		outbox.save(new OutboxEventEntity("identity.account.email-verified", account.id(), account.version(), correlationId,
				Map.of("accountId", account.id().toString(), "status", account.status().name()), verifiedAt));
		if (account.role() == RoleCode.USER) {
			var availableAt = verifiedAt.truncatedTo(ChronoUnit.MICROS);
			outbox.save(new OutboxEventEntity("identity.user-notification.fact", account.id(), account.version(),
					correlationId, Map.of("recipientId", account.id().toString(), "actorType", account.role().name(),
							"factType", "ACCOUNT_ACTIVATED", "availableAt", availableAt.toString()), availableAt));
		}
	}

	public record RegistrationRecord(UUID accountId, AccountStatus status, Instant createdAt) {
	}

	public record VerificationRecord(UUID tokenId, UUID accountId, AccountStatus status, RoleCode role,
			Instant expiresAt, Instant consumedAt, Instant invalidatedAt) {
	}

}
