package com.mentalbridge.consultation.credits;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.mentalbridge.consultation.entitlement.CurrentServiceEntitlementService;
import com.mentalbridge.consultation.entitlement.EntitlementSource;
import com.mentalbridge.consultation.entitlement.ServicePackage;

@Repository
class ServiceCreditRepository {

	private final JdbcClient jdbc;

	ServiceCreditRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<ExistingCommand> findCommand(UUID accountId, String idempotencyKey) {
		return jdbc.sql("""
				select credit_id, event_type, appointment_id from service_credit_ledger
				where account_id=:accountId and idempotency_key=:key
				""").param("accountId", accountId).param("key", idempotencyKey)
				.query((row, ignored) -> new ExistingCommand(row.getObject("credit_id", UUID.class),
						CreditEventType.valueOf(row.getString("event_type")), row.getObject("appointment_id", UUID.class)))
				.optional();
	}

	Optional<CreditState> lockCreditState(UUID creditId, UUID accountId) {
		return jdbc.sql("""
				select c.state, c.appointment_id, p.period_end from service_credit c
				join service_credit_period p on p.id=c.period_id
				where c.id=:creditId and p.account_id=:accountId for update
				""").param("creditId", creditId).param("accountId", accountId)
				.query((row, ignored) -> new CreditState(row.getString("state"),
						row.getObject("appointment_id", UUID.class), row.getTimestamp("period_end").toInstant())).optional();
	}

	void updateState(UUID creditId, String state, UUID appointmentId, Instant now) {
		jdbc.sql("""
				update service_credit set state=:state, appointment_id=:appointmentId,
				updated_at=:now, version=version+1 where id=:creditId
				""").param("state", state).param("appointmentId", appointmentId)
				.param("now", database(now))
				.param("creditId", creditId).update();
	}

	void insertTransitionLedger(UUID creditId, UUID accountId, CreditEventType eventType, UUID appointmentId,
			String idempotencyKey, Instant now) {
		jdbc.sql("""
				insert into service_credit_ledger (
				    id, credit_id, account_id, event_type, appointment_id, idempotency_key, occurred_at
				) values (:id, :creditId, :accountId, :eventType, :appointmentId, :key, :now)
				""").param("id", UUID.randomUUID()).param("creditId", creditId).param("accountId", accountId)
				.param("eventType", eventType.name()).param("appointmentId", appointmentId).param("key", idempotencyKey)
				.param("now", database(now)).update();
	}

	Optional<ExistingAdjustment> findAdjustment(UUID accountId, String idempotencyKey) {
		return jdbc.sql("""
				select credit_id, appointment_id from service_credit_ledger
				where account_id=:accountId and idempotency_key=:key and event_type='ADJUSTED_RELEASED'
				""").param("accountId", accountId).param("key", idempotencyKey)
				.query((row, ignored) -> new ExistingAdjustment(row.getObject("credit_id", UUID.class),
						row.getObject("appointment_id", UUID.class))).optional();
	}

	Optional<AdjustmentCredit> lockAdjustmentCredit(UUID creditId, UUID accountId) {
		return jdbc.sql("""
				select c.state, c.appointment_id from service_credit c
				join service_credit_period p on p.id=c.period_id
				where c.id=:creditId and p.account_id=:accountId for update
				""").param("creditId", creditId).param("accountId", accountId)
				.query((row, ignored) -> new AdjustmentCredit(row.getString("state"),
						row.getObject("appointment_id", UUID.class))).optional();
	}

	void releaseAdjusted(UUID creditId, UUID accountId, UUID appointmentId, String idempotencyKey, Instant instant) {
		var now = database(instant);
		jdbc.sql("""
				update service_credit set state='AVAILABLE', appointment_id=null, updated_at=:now, version=version+1
				where id=:creditId
				""").param("now", now).param("creditId", creditId).update();
		jdbc.sql("""
				insert into service_credit_ledger (
				 id, credit_id, account_id, event_type, appointment_id, idempotency_key, occurred_at
				) values (:id, :creditId, :accountId, 'ADJUSTED_RELEASED', :appointmentId, :key, :now)
				""").param("id", UUID.randomUUID()).param("creditId", creditId).param("accountId", accountId)
				.param("appointmentId", appointmentId).param("key", idempotencyKey).param("now", now).update();
	}

	void insertPeriod(CurrentServiceEntitlementService.EntitlementDecision entitlement, String planVersion,
			String creditPolicyVersion, int allocatedCount, long creditAllocation, Instant now) {
		jdbc.sql("""
				insert into service_credit_period (
				    id, account_id, plan_version, credit_policy_version, package_code, source, source_reference,
				    period_start, period_end, allocated_count, credit_allocation_minor, created_at, updated_at
				) values (
				    :id, :accountId, :planVersion, :creditPolicyVersion, :packageCode, :source, :sourceReference,
				    :periodStart, :periodEnd, :allocatedCount, :creditAllocation, :now, :now
				) on conflict (account_id, plan_version, period_start, period_end) do nothing
				""").param("id", UUID.randomUUID()).param("accountId", entitlement.accountId())
				.param("planVersion", planVersion).param("packageCode", entitlement.packageCode().name())
				.param("creditPolicyVersion", creditPolicyVersion)
				.param("source", entitlement.source().name()).param("sourceReference", entitlement.sourceReference())
				.param("periodStart", database(entitlement.effectiveFrom()))
				.param("periodEnd", database(entitlement.effectiveUntil()))
				.param("allocatedCount", allocatedCount)
				.param("creditAllocation", creditAllocation)
				.param("now", database(now)).update();
	}

	void raiseAllocation(UUID periodId, ServicePackage packageCode, int allocatedCount, int previous, Instant now) {
		jdbc.sql("""
				update service_credit_period
				set package_code=:packageCode, allocated_count=:allocatedCount, updated_at=:now, version=version+1
				where id=:id and allocated_count=:previous
				""").param("packageCode", packageCode.name()).param("allocatedCount", allocatedCount)
				.param("now", database(now)).param("id", periodId).param("previous", previous).update();
	}

	Optional<PurchasedPlan> findEstablishedPlan(CurrentServiceEntitlementService.EntitlementDecision entitlement) {
		return jdbc.sql("""
				select plan_version, credit_allocation_minor from service_credit_period
				where account_id=:accountId and source_reference=:source
				  and period_start=:periodStart and period_end=:periodEnd
				  and (source <> 'PAID' or package_code=:packageCode)
				""").param("accountId", entitlement.accountId()).param("source", entitlement.sourceReference())
				.param("periodStart", database(entitlement.effectiveFrom()))
				.param("periodEnd", database(entitlement.effectiveUntil()))
				.param("packageCode", entitlement.packageCode().name())
				.query((row, ignored) -> new PurchasedPlan(row.getString("plan_version"),
						row.getLong("credit_allocation_minor"), true)).optional();
	}

	Optional<PurchasedPlan> findPurchasedPlan(CurrentServiceEntitlementService.EntitlementDecision entitlement) {
		return jdbc.sql("""
				select v.id, v.credit_value_minor, v.support_plan_enabled from payment_transaction pt
				join user_subscription s on s.id=pt.subscription_id
				join subscription_plan_version v on v.id=pt.target_plan_version_id
				where s.id::text=:source and s.user_id=:accountId
				  and pt.status='SUCCEEDED' and pt.paid_at=:periodStart and v.plan_code=:packageCode
				  and s.plan_version_id=v.id and s.status in ('ACTIVE', 'ENDED')
				  and s.current_period_start=:periodStart and s.current_period_end=:periodEnd
				""").param("source", entitlement.sourceReference()).param("accountId", entitlement.accountId())
				.param("periodStart", database(entitlement.effectiveFrom()))
				.param("periodEnd", database(entitlement.effectiveUntil()))
				.param("packageCode", entitlement.packageCode().name())
				.query((row, ignored) -> new PurchasedPlan(row.getObject("id", UUID.class).toString(),
						row.getLong("credit_value_minor"), row.getBoolean("support_plan_enabled"))).optional();
	}

	CreditPeriod lockPeriod(CurrentServiceEntitlementService.EntitlementDecision entitlement, String planVersion) {
		return jdbc.sql("""
				select id, credit_policy_version, package_code, source, source_reference,
				       allocated_count, credit_allocation_minor
				from service_credit_period
				where account_id=:accountId and plan_version=:planVersion
				  and period_start=:periodStart and period_end=:periodEnd
				for update
				""").param("accountId", entitlement.accountId()).param("planVersion", planVersion)
				.param("periodStart", database(entitlement.effectiveFrom()))
				.param("periodEnd", database(entitlement.effectiveUntil()))
				.query((row, ignored) -> new CreditPeriod(row.getObject("id", UUID.class), row.getString("credit_policy_version"),
						ServicePackage.valueOf(row.getString("package_code")),
						EntitlementSource.valueOf(row.getString("source")), row.getString("source_reference"),
						row.getInt("allocated_count"), row.getLong("credit_allocation_minor"))).single();
	}

	Optional<UUID> insertCredit(UUID periodId, int ordinal, Instant now) {
		return jdbc.sql("""
				insert into service_credit (id, period_id, ordinal, state, created_at, updated_at)
				values (:id, :periodId, :ordinal, 'AVAILABLE', :now, :now)
				on conflict (period_id, ordinal) do nothing returning id
				""").param("id", UUID.randomUUID()).param("periodId", periodId).param("ordinal", ordinal)
				.param("now", database(now)).query(UUID.class).optional();
	}

	void insertProvisionLedger(UUID creditId, UUID periodId, int ordinal, Instant now) {
		jdbc.sql("""
				insert into service_credit_ledger (
				    id, credit_id, account_id, event_type, appointment_id, idempotency_key, occurred_at
				) select :id, :creditId, account_id, 'PROVISIONED', null, :key, :now
				  from service_credit_period where id=:periodId
				""").param("id", UUID.randomUUID()).param("creditId", creditId).param("key", "provision:" + periodId + ":" + ordinal)
				.param("now", database(now)).param("periodId", periodId).update();
	}

	Map<String, Integer> countByState(UUID periodId) {
		return jdbc.sql("""
				select state, count(*)::integer as count from service_credit
				where period_id=:periodId group by state
				""").param("periodId", periodId).query((row, ignored) -> Map.entry(row.getString("state"), row.getInt("count")))
				.list().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
	}

	int countReleased(UUID accountId) {
		return jdbc.sql("""
				select count(*)::integer from service_credit_ledger
				where account_id=:accountId and event_type='RELEASED'
				""").param("accountId", accountId).query(Integer.class).single();
	}

	int countActiveReservations(UUID accountId) {
		return jdbc.sql("""
				select count(*)::integer from appointment
				where user_account_id=:accountId and status in ('REQUESTED', 'CONFIRMED', 'IN_PROGRESS')
				""").param("accountId", accountId).query(Integer.class).single();
	}

	// shortcut: upgrade hold/release/revoke facts stay out of owner history until the CreditLedgerEventType contract lists them.
	List<ServiceCreditResponse.LedgerEvent> history(UUID accountId, int limit) {
		return jdbc.sql("""
				select l.id, l.credit_id, l.event_type, p.source, p.package_code,
				       p.credit_policy_version, l.appointment_id, l.occurred_at
				from service_credit_ledger l
				join service_credit c on c.id=l.credit_id
				join service_credit_period p on p.id=c.period_id
				where l.account_id=:accountId and l.event_type not in ('UPGRADE_HELD', 'UPGRADE_RELEASED', 'UPGRADE_REVOKED')
				order by l.occurred_at desc, l.id desc limit :limit
				""").param("accountId", accountId).param("limit", limit)
				.query((row, ignored) -> new ServiceCreditResponse.LedgerEvent(row.getObject("id", UUID.class),
						row.getObject("credit_id", UUID.class), CreditEventType.valueOf(row.getString("event_type")),
						EntitlementSource.valueOf(row.getString("source")),
						ServicePackage.valueOf(row.getString("package_code")),
						row.getString("credit_policy_version"),
						row.getObject("appointment_id", UUID.class), row.getTimestamp("occurred_at").toInstant())).list();
	}

	private OffsetDateTime database(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	record PurchasedPlan(String planVersion, long creditAllocation, boolean supportPlanEnabled) { }

	record CreditPeriod(UUID id, String creditPolicyVersion, ServicePackage packageCode, EntitlementSource source,
			String sourceReference, int allocatedCount, long creditAllocationVnd) {
	}

	record CreditState(String state, UUID appointmentId, Instant periodEnd) {
	}

	record ExistingCommand(UUID creditId, CreditEventType eventType, UUID appointmentId) {
	}

	record ExistingAdjustment(UUID creditId, UUID appointmentId) { }

	record AdjustmentCredit(String state, UUID appointmentId) { }
}
