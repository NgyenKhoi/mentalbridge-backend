package com.mentalbridge.consultation.credits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;

import com.mentalbridge.consultation.ConsultationTestProperties;
import com.mentalbridge.consultation.TestcontainersConfiguration;
import com.mentalbridge.consultation.shared.ApiException;

/** Report5 Unit Test UTCIDs MB-065..MB-068 for consultation-credit transition guards and period renewal. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class ServiceCreditTransitionGuardIntegrationTests extends ConsultationTestProperties {

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired ServiceCreditService credits;

	@Test
	void mb065Utcid03HeldCreditCannotBeReservedAgainByAnotherCommand() {
		var userId = plusUser();
		var credit = creditIds(userId).getFirst();
		credits.transition(userId, credit, UUID.randomUUID(), CreditEventType.HELD, "mb065-hold-first-0001");

		assertConflict(() -> credits.transition(userId, credit, UUID.randomUUID(), CreditEventType.HELD,
				"mb065-hold-second-001"), "SERVICE_CREDIT_TRANSITION_CONFLICT");
		assertThat(state(credit)).isEqualTo("HELD");
	}

	@Test
	void mb065Utcid04UnknownCreditIsNotFound() {
		var userId = plusUser();
		assertThatThrownBy(() -> credits.transition(userId, UUID.randomUUID(), UUID.randomUUID(),
				CreditEventType.HELD, "mb065-unknown-credit-1"))
				.isInstanceOfSatisfying(ApiException.class, exception -> {
					assertThat(exception.status()).isEqualTo(HttpStatus.NOT_FOUND);
					assertThat(exception.code()).isEqualTo("SERVICE_CREDIT_NOT_FOUND");
				});
	}

	@Test
	void mb065Utcid06IdempotencyKeyReusedForAnotherTransitionIsRejected() {
		var userId = plusUser();
		var credit = creditIds(userId).getFirst();
		var appointment = UUID.randomUUID();
		credits.transition(userId, credit, appointment, CreditEventType.HELD, "mb065-shared-key-0001");

		assertConflict(() -> credits.transition(userId, credit, appointment, CreditEventType.RELEASED,
				"mb065-shared-key-0001"), "IDEMPOTENCY_KEY_REUSED");
		assertThat(state(credit)).isEqualTo("HELD");
	}

	@Test
	void mb066Utcid03AvailableCreditCannotBeReleasedWithoutHold() {
		var userId = plusUser();
		var credit = creditIds(userId).getFirst();

		assertConflict(() -> credits.transition(userId, credit, UUID.randomUUID(), CreditEventType.RELEASED,
				"mb066-release-avail-01"), "SERVICE_CREDIT_TRANSITION_CONFLICT");
		assertThat(state(credit)).isEqualTo("AVAILABLE");
	}

	@Test
	void mb066Utcid04HeldCreditCannotBeReleasedByAnotherAppointment() {
		var userId = plusUser();
		var credit = creditIds(userId).getFirst();
		credits.transition(userId, credit, UUID.randomUUID(), CreditEventType.HELD, "mb066-hold-owner-0001");

		assertConflict(() -> credits.transition(userId, credit, UUID.randomUUID(), CreditEventType.RELEASED,
				"mb066-release-other-01"), "SERVICE_CREDIT_TRANSITION_CONFLICT");
		assertThat(state(credit)).isEqualTo("HELD");
	}

	@Test
	void mb066Utcid05HeldCreditFromEndedPeriodIsReleasedOnceButCannotBeHeldAgain() {
		var userId = plusUser();
		var credit = creditIds(userId).getFirst();
		var appointment = UUID.randomUUID();
		credits.transition(userId, credit, appointment, CreditEventType.HELD, "mb066-hold-ended-0001");
		jdbc.sql("update service_credit_period set period_end=:end where account_id=:id")
				.param("end", OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1)).param("id", userId).update();

		credits.transition(userId, credit, appointment, CreditEventType.RELEASED, "mb066-release-ended-01");
		credits.transition(userId, credit, appointment, CreditEventType.RELEASED, "mb066-release-ended-01");
		assertThat(state(credit)).isEqualTo("AVAILABLE");
		assertThat(jdbc.sql("""
				select count(*) from service_credit_ledger where credit_id=:id and event_type='RELEASED'
				""").param("id", credit).query(Long.class).single()).isEqualTo(1L);
		assertConflict(() -> credits.transition(userId, credit, UUID.randomUUID(), CreditEventType.HELD,
				"mb066-rehold-ended-001"), "SERVICE_CREDIT_PERIOD_EXPIRED");
	}

	@Test
	void mb067Utcid03AvailableCreditCannotBeConsumedWithoutHold() {
		var userId = plusUser();
		var credit = creditIds(userId).getFirst();

		assertConflict(() -> credits.transition(userId, credit, UUID.randomUUID(), CreditEventType.CONSUMED,
				"mb067-consume-avail-1"), "SERVICE_CREDIT_TRANSITION_CONFLICT");
		assertThat(state(credit)).isEqualTo("AVAILABLE");
	}

	@Test
	void mb067Utcid04HeldCreditCannotBeConsumedByAnotherAppointment() {
		var userId = plusUser();
		var credit = creditIds(userId).getFirst();
		credits.transition(userId, credit, UUID.randomUUID(), CreditEventType.HELD, "mb067-hold-owner-0001");

		assertConflict(() -> credits.transition(userId, credit, UUID.randomUUID(), CreditEventType.CONSUMED,
				"mb067-consume-other-1"), "SERVICE_CREDIT_TRANSITION_CONFLICT");
		assertThat(state(credit)).isEqualTo("HELD");
	}

	@Test
	void mb067Utcid05ConsumedCreditRejectsANewConsumeCommand() {
		var userId = plusUser();
		var credit = creditIds(userId).getFirst();
		var appointment = UUID.randomUUID();
		credits.transition(userId, credit, appointment, CreditEventType.HELD, "mb067-hold-consume-01");
		credits.transition(userId, credit, appointment, CreditEventType.CONSUMED, "mb067-consume-first-1");

		assertConflict(() -> credits.transition(userId, credit, appointment, CreditEventType.CONSUMED,
				"mb067-consume-again-1"), "SERVICE_CREDIT_TRANSITION_CONFLICT");
		assertThat(state(credit)).isEqualTo("CONSUMED");
	}

	@Test
	void mb068Utcid02NewPlusPeriodGrantsFourFreshCreditsWithoutRollover() throws Exception {
		var userId = UUID.randomUUID();
		var now = OffsetDateTime.now(ZoneOffset.UTC).withNano(0);
		insertEntitlement(userId, "mb068-period-a", now.minusHours(2), now.plusHours(1));
		var periodA = creditIds(userId);
		var appointment = UUID.randomUUID();
		credits.transition(userId, periodA.getFirst(), appointment, CreditEventType.HELD, "mb068-hold-period-a1");
		credits.transition(userId, periodA.getFirst(), appointment, CreditEventType.CONSUMED, "mb068-consume-perio-a");
		jdbc.sql("update service_credit_period set period_end=:end where account_id=:id")
				.param("end", now.minusMinutes(30)).param("id", userId).update();
		jdbc.sql("""
				update current_service_entitlement set source_reference='mb068-period-b',
				 effective_from=:from, effective_until=:until, version=version+1 where account_id=:id
				""").param("from", now.minusMinutes(15)).param("until", now.plusDays(30)).param("id", userId).update();

		mvc.perform(get("/api/v1/service-credits").with(jwt().jwt(token -> token.subject(userId.toString()))
				.authorities(new SimpleGrantedAuthority("ROLE_USER"))))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.packageCode").value("PLUS"))
				.andExpect(jsonPath("$.sourceReference").value("mb068-period-b"))
				.andExpect(jsonPath("$.policyVersion").value("consultation-credit-v2"))
				.andExpect(jsonPath("$.balance.available").value(4))
				.andExpect(jsonPath("$.balance.consumed").value(0))
				.andExpect(jsonPath("$.balance.total").value(4))
				.andExpect(jsonPath("$.reservationCapacity.maximum").value(2));
		assertThat(jdbc.sql("select count(*) from service_credit_period where account_id=:id")
				.param("id", userId).query(Long.class).single()).isEqualTo(2L);
		assertThat(jdbc.sql("""
				select count(*) from service_credit c join service_credit_period p on p.id=c.period_id
				where p.account_id=:id and p.source_reference='mb068-period-a' and c.state='AVAILABLE'
				""").param("id", userId).query(Long.class).single()).isEqualTo(3L);
	}

	private UUID plusUser() {
		var userId = UUID.randomUUID();
		var now = OffsetDateTime.now(ZoneOffset.UTC).withNano(0);
		insertEntitlement(userId, "credit-guard-" + userId, now.minusHours(1), now.plusDays(30));
		return userId;
	}

	private List<UUID> creditIds(UUID userId) {
		assertThat(credits.current(userId).balance().available()).isEqualTo(4);
		return jdbc.sql("""
				select c.id from service_credit c join service_credit_period p on p.id=c.period_id
				where p.account_id=:id order by c.ordinal
				""").param("id", userId).query(UUID.class).list();
	}

	private String state(UUID creditId) {
		return jdbc.sql("select state from service_credit where id=:id").param("id", creditId)
				.query(String.class).single();
	}

	private void assertConflict(ThrowingCallable command, String code) {
		assertThatThrownBy(command).isInstanceOfSatisfying(ApiException.class, exception -> {
			assertThat(exception.status()).isEqualTo(HttpStatus.CONFLICT);
			assertThat(exception.code()).isEqualTo(code);
		});
	}

	private void insertEntitlement(UUID accountId, String sourceReference, OffsetDateTime from, OffsetDateTime until) {
		jdbc.sql("""
				insert into current_service_entitlement (
				 account_id, package_code, source, source_reference, established_by,
				 effective_from, effective_until, policy_version
				) values (:id, 'PLUS', 'DEMO', :reference, :actor, :from, :until, 'service-entitlement-v1')
				""").param("id", accountId).param("reference", sourceReference).param("actor", UUID.randomUUID())
				.param("from", from).param("until", until).update();
	}
}
