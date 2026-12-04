package com.mentalbridge.identity.authentication;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.identity.account.AccountEntity;
import com.mentalbridge.identity.account.AccountRepository;
import com.mentalbridge.identity.account.AccountStatus;
import com.mentalbridge.identity.account.RoleCode;
import com.mentalbridge.identity.registration.RegistrationController.PublicActorType;
import com.mentalbridge.identity.registration.RegistrationPersistence;

/**
 * Signs in with a verified Google identity: the linked account first, otherwise the account with the
 * same email (merged, owner decision 2026-12-03), otherwise a new verified public account.
 */
@Service
public class GoogleSignInService {

	static final String PROVIDER = "GOOGLE";

	private final AuthenticationPersistence persistence;
	private final AccountRepository accounts;
	private final RegistrationPersistence registrations;
	private final AuthenticateAccountService authentication;
	private final Clock clock;

	public GoogleSignInService(AuthenticationPersistence persistence, AccountRepository accounts,
			RegistrationPersistence registrations, AuthenticateAccountService authentication, Clock clock) {
		this.persistence = persistence;
		this.accounts = accounts;
		this.registrations = registrations;
		this.authentication = authentication;
		this.clock = clock;
	}

	@Transactional
	public AuthenticateAccountService.TokenPair signIn(GoogleTokenExchange.GoogleIdentity google,
			PublicActorType actorType, String deviceLabel, UUID correlationId) {
		var now = clock.instant();
		var account = persistence.findLinkedAccountId(PROVIDER, google.subject())
				.map(accountId -> accounts.findByIdForUpdate(accountId).orElseThrow(InvalidCredentialsException::new))
				.orElseGet(() -> linkByEmail(google, actorType, correlationId, now));
		if (account.status() != AccountStatus.ACTIVE) {
			throw new InvalidCredentialsException();
		}
		if (actorType != null && !account.role().name().equals(actorType.name())) {
			throw new GoogleSignInException(GoogleSignInException.Reason.ROLE_MISMATCH);
		}
		return authentication.startSession(account.id(), account.role(), deviceLabel, now);
	}

	private AccountEntity linkByEmail(GoogleTokenExchange.GoogleIdentity google, PublicActorType actorType,
			UUID correlationId, Instant now) {
		var email = google.email().strip().toLowerCase(Locale.ROOT);
		var account = accounts.findByEmailForUpdate(email).orElse(null);
		if (account == null) {
			var role = actorType == null ? RoleCode.USER : RoleCode.valueOf(actorType.name());
			account = registrations.createVerified(email, role, correlationId, now);
		}
		else if (account.status() == AccountStatus.PENDING_EMAIL_VERIFICATION) {
			registrations.activateByProvider(account, correlationId, now);
		}
		if (account.status() == AccountStatus.ACTIVE) {
			persistence.linkFederatedIdentity(account.id(), PROVIDER, google.subject(), now);
		}
		return account;
	}

}
