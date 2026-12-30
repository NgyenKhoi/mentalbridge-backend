package com.mentalbridge.consultation.credits;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class ServiceCreditLedger {

	private final JdbcClient jdbc;

	public ServiceCreditLedger(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public boolean releaseHeld(UUID creditId, UUID appointmentId, UUID accountId, String idempotencyKey, Instant now) {
		var released = jdbc.sql("""
				update service_credit credit set state='AVAILABLE', appointment_id=null,
				updated_at=:now, version=version+1
				where credit.id=:creditId and credit.state='HELD'
				and credit.appointment_id=:appointmentId
				and exists (
				    select 1 from service_credit_period period
				    where period.id=credit.period_id and period.account_id=:userId
				)
				""").param("now", database(now)).param("creditId", creditId)
				.param("appointmentId", appointmentId).param("userId", accountId).update();
		if (released != 1) return false;

		jdbc.sql("""
				insert into service_credit_ledger (
				    id, credit_id, account_id, event_type, appointment_id, idempotency_key, occurred_at
				) values (:id, :creditId, :accountId, 'RELEASED', :appointmentId, :key, :now)
				""").param("id", UUID.randomUUID()).param("creditId", creditId)
				.param("accountId", accountId).param("appointmentId", appointmentId)
				.param("key", idempotencyKey).param("now", database(now)).update();
		return true;
	}

	public boolean revokeHeld(UUID creditId, UUID appointmentId, UUID actorId, Instant now) {
		var revokedCredit = jdbc.sql("""
				update service_credit set state='REVOKED', appointment_id=null, updated_at=:now, version=version+1
				 where id=:id and state='HELD' and appointment_id=:appointmentId
				""").param("now", database(now)).param("id", creditId)
				.param("appointmentId", appointmentId).update();
		if (revokedCredit != 1) return false;
		revocationLedger(creditId, actorId, appointmentId, now);
		return true;
	}

	public boolean revokeUnused(UUID creditId, UUID actorId, Instant now) {
		var revoked = jdbc.sql("""
				update service_credit set state='REVOKED', appointment_id=null, updated_at=:now, version=version+1
				 where id=:id and state in ('AVAILABLE','UPGRADE_HELD')
				""").param("now", database(now)).param("id", creditId).update();
		if (revoked != 1) return false;
		revocationLedger(creditId, actorId, null, now);
		return true;
	}

	public void holdForUpgrade(UUID upgradeId, Instant now) {
		jdbc.sql("""
				with moved as (
				 update service_credit c set state='UPGRADE_HELD', updated_at=:now, version=c.version+1
				 from subscription_upgrade_credit uc, service_credit_period p
				 where uc.upgrade_id=:upgradeId and uc.credit_id=c.id and p.id=c.period_id
				 returning c.id, p.account_id, uc.upgrade_id
				)
				""" + upgradeLedger("UPGRADE_HELD", "upgrade-hold:"))
				.param("now", database(now)).param("upgradeId", upgradeId).update();
	}

	public void revokeUpgradeHeld(UUID paymentId, Instant now) {
		jdbc.sql("""
				with moved as (
				 update service_credit c set state='REVOKED', updated_at=:now, version=c.version+1
				 from subscription_upgrade_credit uc join subscription_upgrade u on u.id=uc.upgrade_id,
				  service_credit_period p
				 where u.payment_id=:paymentId and uc.credit_id=c.id and c.state='UPGRADE_HELD' and p.id=c.period_id
				 returning c.id, p.account_id, uc.upgrade_id
				)
				""" + upgradeLedger("UPGRADE_REVOKED", "upgrade-revoke:"))
				.param("now", database(now)).param("paymentId", paymentId).update();
	}

	// One release event whether the credit returns AVAILABLE or EXPIRED, as appointment releases do.
	public void releaseUpgradeHeld(UUID paymentId, Instant now) {
		jdbc.sql("""
				with moved as (
				 update service_credit c set state=case when p.period_end > :now then 'AVAILABLE' else 'EXPIRED' end,
				  updated_at=:now, version=c.version+1
				 from service_credit_period p, subscription_upgrade_credit uc, subscription_upgrade u
				 where c.period_id=p.id and u.id=uc.upgrade_id and uc.credit_id=c.id
				  and u.payment_id=:paymentId and c.state='UPGRADE_HELD'
				 returning c.id, p.account_id, uc.upgrade_id
				)
				""" + upgradeLedger("UPGRADE_RELEASED", "upgrade-release:"))
				.param("now", database(now)).param("paymentId", paymentId).update();
	}

	private String upgradeLedger(String eventType, String keyPrefix) {
		return """
				insert into service_credit_ledger
				 (id, credit_id, account_id, event_type, appointment_id, idempotency_key, occurred_at)
				select gen_random_uuid(), id, account_id, '%s', null, '%s' || upgrade_id || ':' || id, :now from moved
				""".formatted(eventType, keyPrefix);
	}

	private void revocationLedger(UUID creditId, UUID actorId, UUID appointmentId, Instant now) {
		jdbc.sql("""
				insert into service_credit_ledger
				 (id, credit_id, account_id, event_type, appointment_id, idempotency_key, occurred_at)
				values (:id, :creditId, :actorId, 'REVOKED', :appointmentId, :key, :now)
				""").param("id", UUID.randomUUID()).param("creditId", creditId).param("actorId", actorId)
				.param("appointmentId", appointmentId).param("key", "subscription-cancel:" + creditId).param("now", database(now)).update();
	}

	private OffsetDateTime database(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}
}
