package com.mentalbridge.identity.account;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.mentalbridge.identity.retention.DeletionHoldReason;
import com.mentalbridge.identity.retention.DeletionHoldType;
import com.mentalbridge.identity.retention.RetentionOwnerService;

class AdministrationAuditRetentionBoundaryTests {

	private static final Instant NOW = Instant.parse("2026-12-28T00:00:00Z");

	private final SecurityAuditEventRepository repository = mock(SecurityAuditEventRepository.class);
	private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AdministrationAuditController(
			new AdministrationAuditService(repository, mock(AccountRepository.class), Clock.fixed(NOW, ZoneOffset.UTC))))
			.build();

	@ParameterizedTest
	@EnumSource(RetentionOwnerService.class)
	void retentionEventsKeepTheirOwnerAndDomainAndBothCanBeFiltered(RetentionOwnerService owner) throws Exception {
		stored(owner.name(), "HOLD_ACTIVE");

		mvc.perform(get("/api/v1/admin/audit-events").param("domain", "DATA_RETENTION")
				.param("sourceService", owner.name()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items[0].domain").value("DATA_RETENTION"))
				.andExpect(jsonPath("$.items[0].sourceService").value(owner.name()))
				.andExpect(jsonPath("$.items[0].reasonCode").value("HOLD_ACTIVE"));
	}

	@ParameterizedTest
	@MethodSource("retentionReasonCodes")
	void retentionReasonCodesAreShown(String reasonCode) throws Exception {
		stored("IDENTITY", reasonCode);

		mvc.perform(get("/api/v1/admin/audit-events")).andExpect(status().isOk())
				.andExpect(jsonPath("$.items[0].reasonCode").value(reasonCode));
	}

	@Test
	void retentionEventsAreExportedUnderTheirOwnDomain() throws Exception {
		stored("JOURNAL_AI", "CAPABILITY_UNAVAILABLE");

		mvc.perform(get("/api/v1/admin/audit-events/export").param("domain", "DATA_RETENTION"))
				.andExpect(status().isOk())
				.andExpect(content().string(org.hamcrest.Matchers.containsString("\"JOURNAL_AI\",\"DATA_RETENTION\"")));
	}

	private void stored(String sourceService, String reasonCode) {
		when(repository.findAll(any(Specification.class), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(
				new SecurityAuditEventEntity(UUID.randomUUID(), null, null, "DATA_DELETION_RETRY_REQUESTED", "DENIED",
						reasonCode, UUID.randomUUID(), "b".repeat(64), sourceService, "DATA_RETENTION",
						NOW.minusSeconds(60), NOW.minusSeconds(60)))));
	}

	private static Stream<String> retentionReasonCodes() {
		var recorded = Stream.of("CAPABILITY_UNAVAILABLE", "LOCK_ACQUISITION_FAILED", "CONCURRENT_SWEEP_RUNNING",
				"RETRY_EXHAUSTED", "PURGE_COMPLETED", "SWEEP_EXECUTION_FAILED", "ALREADY_COMPLETED", "HOLD_ACTIVE",
				"EXECUTION_SCHEDULE_NOT_REACHED", "MISSING_OWNER_FACTS", "MISSING_IDENTITY_FACT",
				"EXTERNAL_OWNER_RETRY_UNSUPPORTED", "DELETION_COMPLETED", "DELETION_ATTEMPTED_IN_PROGRESS",
				"ACCOUNT_NOT_FOUND", "LEGAL_HOLD_UNRECOGNIZED_REASON");
		var holds = Stream.of(DeletionHoldType.LEGAL_HOLD, DeletionHoldType.OPERATIONAL_HOLD,
				DeletionHoldType.DISPUTE_HOLD)
				.flatMap(type -> Stream.of(DeletionHoldReason.values()).map(reason -> type + "_" + reason));
		return Stream.concat(recorded, holds);
	}

}
