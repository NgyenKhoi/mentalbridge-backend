package com.mentalbridge.identity.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class InternalNotificationDeliveryControllerTests {

	private static final String TOKEN = "test-notification-service-token-at-least-32-characters";
	private static final Instant NOW = Instant.parse("2027-01-02T00:00:00Z");

	private final AccountRepository repository = mock(AccountRepository.class);

	@Test
	void returnsOnlyAnActiveVerifiedDeliveryContactWithTheScopedToken() {
		var account = AccountEntity.pending("owner@example.test", "hash", RoleCode.USER, NOW);
		account.activate(NOW);
		when(repository.findById(account.id())).thenReturn(Optional.of(account));
		var controller = new InternalNotificationDeliveryController(new AccountQueryService(repository), TOKEN);

		assertThat(controller.deliveryContact(account.id(), TOKEN).email()).isEqualTo("owner@example.test");
	}

	@Test
	void returnsAVerifiedSpecialistContactBecauseThisReadHasNoRoleFilter() {
		var account = AccountEntity.pending("specialist@example.test", "hash", RoleCode.SPECIALIST, NOW);
		account.activate(NOW);
		when(repository.findById(account.id())).thenReturn(Optional.of(account));
		var controller = new InternalNotificationDeliveryController(new AccountQueryService(repository), TOKEN);

		assertThat(controller.deliveryContact(account.id(), TOKEN).email()).isEqualTo("specialist@example.test");
	}

	@Test
	void hidesAnUnverifiedAccountAsNotFound() {
		var pending = AccountEntity.pending("pending@example.test", "hash", RoleCode.USER, NOW);
		when(repository.findById(pending.id())).thenReturn(Optional.of(pending));
		var controller = new InternalNotificationDeliveryController(new AccountQueryService(repository), TOKEN);

		assertThatThrownBy(() -> controller.deliveryContact(pending.id(), TOKEN))
				.isInstanceOf(ResponseStatusException.class)
				.hasMessageContaining("404");
	}

	@Test
	void rejectsAnInvalidServiceTokenWithoutReturningTheAddress() {
		var controller = new InternalNotificationDeliveryController(new AccountQueryService(repository), TOKEN);
		assertThatThrownBy(() -> controller.deliveryContact(UUID.randomUUID(), "wrong"))
				.isInstanceOf(ResponseStatusException.class)
				.hasMessageContaining("401");
	}
}
