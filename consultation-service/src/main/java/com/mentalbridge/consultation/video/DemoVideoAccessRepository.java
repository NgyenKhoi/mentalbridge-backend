package com.mentalbridge.consultation.video;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class DemoVideoAccessRepository {

	private final JdbcClient jdbc;

	DemoVideoAccessRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	boolean hasCurrentDemoEntitlement(UUID userId, Instant now) {
		return jdbc.sql("""
				select exists(select 1 from current_service_entitlement
				 where account_id=:userId and source='DEMO' and package_code in ('PLUS','PREMIUM')
				 and effective_from<=:now and effective_until>:now)
				""").param("userId", userId).param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
				.query(Boolean.class).single();
	}

	boolean hasHeldDemoCredit(UUID userId, UUID creditId, Instant now) {
		return jdbc.sql("""
				select exists(select 1 from service_credit c join service_credit_period p on p.id=c.period_id
				 where c.id=:creditId and p.account_id=:userId and p.source='DEMO' and c.state='HELD'
				 and p.period_start<=:now and p.period_end>:now)
				""").param("creditId", creditId).param("userId", userId)
				.param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC)).query(Boolean.class).single();
	}
}
