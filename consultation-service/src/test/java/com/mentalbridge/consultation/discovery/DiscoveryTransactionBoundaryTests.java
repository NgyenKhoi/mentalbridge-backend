package com.mentalbridge.consultation.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.RecordingTransactionManager;
import com.mentalbridge.consultation.availability.AvailabilityProperties;
import com.mentalbridge.consultation.entitlement.CurrentServiceEntitlementService;
import com.mentalbridge.consultation.entitlement.ServicePackage;
import com.mentalbridge.consultation.shared.ApiException;

class DiscoveryTransactionBoundaryTests {

	private final CareSupportEvaluationClient care = mock(CareSupportEvaluationClient.class);
	private final CurrentServiceEntitlementService entitlements = mock(CurrentServiceEntitlementService.class);

	@Test
	void careIsCalledWithoutAnOpenDatabaseTransaction() {
		var transactionActive = new ArrayList<Boolean>();
		when(care.get(any(), anyString())).thenAnswer(ignored -> {
			transactionActive.add(TransactionSynchronizationManager.isActualTransactionActive());
			return null;
		});
		var user = UUID.randomUUID();
		when(entitlements.current(user)).thenReturn(new CurrentServiceEntitlementService.EntitlementDecision(user,
				ServicePackage.FREE, null, null, null, null, null, 0, null));
		var criteria = new DiscoveryService.Criteria(UUID.randomUUID(), null, null, null, null, null, null);

		new ApplicationContextRunner().withUserConfiguration(Transactions.class)
				.withBean(RecordingTransactionManager.class)
				.withBean(JdbcClient.class, DiscoveryTransactionBoundaryTests::databaseWithoutSpecialists)
				.withBean(CurrentServiceEntitlementService.class, () -> entitlements)
				.withBean(AvailabilityProperties.class, () -> new AvailabilityProperties(false))
				.withBean(ObjectMapper.class)
				.withBean(Clock.class, Clock::systemUTC)
				.withBean(ScreeningContextResolver.class, () -> new ScreeningContextResolver(care))
				.withBean(DiscoveryRepository.class)
				.withBean(DiscoveryService.class)
				.run(context -> {
					var discovery = context.getBean(DiscoveryService.class);
					assertThat(discovery.discover(user, "token", criteria, 10, null).items()).isEmpty();
					assertThatThrownBy(() -> discovery.detail(user, "token", UUID.randomUUID(), criteria))
							.isInstanceOf(ApiException.class);
				});

		assertThat(transactionActive).containsExactly(false, false);
	}

	@SuppressWarnings("unchecked")
	private static JdbcClient databaseWithoutSpecialists() {
		var jdbc = mock(JdbcClient.class);
		var statement = mock(JdbcClient.StatementSpec.class);
		var rows = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(anyString())).thenReturn(statement);
		when(statement.param(anyString(), any())).thenReturn(statement);
		when(statement.query(any(RowMapper.class))).thenReturn(rows);
		when(rows.list()).thenReturn(List.of());
		return jdbc;
	}

	@Configuration(proxyBeanMethods = false)
	@EnableTransactionManagement(proxyTargetClass = true)
	static class Transactions { }
}
