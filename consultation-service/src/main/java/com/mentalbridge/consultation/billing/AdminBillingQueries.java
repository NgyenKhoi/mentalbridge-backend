package com.mentalbridge.consultation.billing;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.shared.ApiException;

@Repository
public class AdminBillingQueries {

	// An ACTIVE row whose paid period has elapsed reads as ENDED before the scheduled job writes it.
	public static final String EFFECTIVE_SUBSCRIPTION_STATUS =
			"case when s.status='ACTIVE' and s.current_period_end<=:now then 'ENDED' else s.status end";

	private final JdbcClient jdbc;
	private final Clock clock;

	public AdminBillingQueries(JdbcClient jdbc, Clock clock) {
		this.jdbc = jdbc;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public AdminPaymentResponse payments(
			String status,
			String from,
			String to,
			String toExclusive,
			UUID subscriptionId,
			UUID paymentId,
			String orderId,
			String idempotencyKey,
			String momoRef,
			Integer offset,
			Integer limit) {

		int effectiveLimit = (limit == null || limit <= 0 || limit > 200) ? 200 : limit;
		int effectiveOffset = (offset == null || offset < 0) ? 0 : offset;
		var sql = new StringBuilder("""
				select pt.id, pt.subscription_id, pt.target_plan_version_id, v.plan_code, v.pricing_policy_version,
				 pt.purpose, pt.payment_provider, pt.status, pt.amount_minor, pt.currency,
				 pt.created_at, pt.paid_at, pt.failed_at
				from payment_transaction pt join subscription_plan_version v on v.id=pt.target_plan_version_id
				where 1=1
				""");

		if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
			sql.append(" and pt.status = :status");
		}
		if (subscriptionId != null) {
			sql.append(" and pt.subscription_id = :subscriptionId");
		}
		if (paymentId != null) {
			sql.append(" and pt.id = :paymentId");
		}
		if (orderId != null && !orderId.isBlank()) {
			sql.append(" and (pt.momo_order_id = :orderId or pt.order_code::text = :orderId)");
		}
		if (idempotencyKey != null && !idempotencyKey.isBlank()) {
			sql.append(" and pt.idempotency_key = :idempotencyKey");
		}
		if (momoRef != null && !momoRef.isBlank()) {
			sql.append(" and (pt.momo_order_id = :momoRef or pt.momo_request_id = :momoRef)");
		}
		if (from != null && !from.isBlank()) {
			sql.append(" and pt.created_at >= :from");
		}
		if (to != null && !to.isBlank()) {
			sql.append(" and pt.created_at <= :to");
		}
		if (toExclusive != null && !toExclusive.isBlank()) {
			sql.append(" and pt.created_at < :toExclusive");
		}
		sql.append(" order by pt.created_at desc, pt.id desc limit ").append(effectiveLimit)
				.append(" offset ").append(effectiveOffset);

		var query = jdbc.sql(sql.toString());
		if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
			query = query.param("status", status.toUpperCase());
		}
		if (subscriptionId != null) {
			query = query.param("subscriptionId", subscriptionId);
		}
		if (paymentId != null) {
			query = query.param("paymentId", paymentId);
		}
		if (orderId != null && !orderId.isBlank()) {
			query = query.param("orderId", orderId.trim());
		}
		if (idempotencyKey != null && !idempotencyKey.isBlank()) {
			query = query.param("idempotencyKey", idempotencyKey.trim());
		}
		if (momoRef != null && !momoRef.isBlank()) {
			query = query.param("momoRef", momoRef.trim());
		}
		OffsetDateTime fromDt = null;
		if (to != null && !to.isBlank() && toExclusive != null && !toExclusive.isBlank()) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE_RANGE", "Use either 'to' or 'toExclusive'");
		}
		if (from != null && !from.isBlank()) {
			try {
				fromDt = OffsetDateTime.ofInstant(Instant.parse(from), ZoneOffset.UTC);
				query = query.param("from", fromDt);
			} catch (Exception e) {
				throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE_RANGE", "Invalid 'from' timestamp format");
			}
		}
		if (to != null && !to.isBlank()) {
			try {
				var toDt = OffsetDateTime.ofInstant(Instant.parse(to), ZoneOffset.UTC);
				if (fromDt != null && toDt.isBefore(fromDt)) {
					throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE_RANGE", "'to' date cannot be before 'from' date");
				}
				query = query.param("to", toDt);
			} catch (ApiException e) {
				throw e;
			} catch (Exception e) {
				throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE_RANGE", "Invalid 'to' timestamp format");
			}
		}
		if (toExclusive != null && !toExclusive.isBlank()) {
			try {
				var end = OffsetDateTime.ofInstant(Instant.parse(toExclusive), ZoneOffset.UTC);
				if (fromDt != null && !end.isAfter(fromDt)) {
					throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE_RANGE", "'toExclusive' must be after 'from'");
				}
				query = query.param("toExclusive", end);
			} catch (ApiException e) {
				throw e;
			} catch (Exception e) {
				throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DATE_RANGE", "Invalid 'toExclusive' timestamp format");
			}
		}

		var items = query.query((row, ignored) -> paymentItem(row)).list();

		return new AdminPaymentResponse(clock.instant(), items.size(), items);
	}

	@Transactional(readOnly = true)
	public AdminSubscriptionDetailResponse subscriptionDetail(UUID subscriptionId) {
		var sub = jdbc.sql("""
				select s.id, s.user_id, s.plan_version_id, v.plan_code, v.pricing_policy_version,
				 %s as status,
				 s.current_period_start, s.current_period_end, s.created_at
				from user_subscription s
				join subscription_plan_version v on v.id=s.plan_version_id
				where s.id = :subscriptionId
				""".formatted(EFFECTIVE_SUBSCRIPTION_STATUS)).param("subscriptionId", subscriptionId).param("now", java.sql.Timestamp.from(clock.instant()))
				.query((row, ignored) -> new SubHeader(
						row.getObject("id", UUID.class),
						row.getObject("user_id", UUID.class),
						row.getObject("plan_version_id", UUID.class),
						row.getString("plan_code"),
						row.getString("pricing_policy_version"),
						row.getString("status"),
						instant(row, "current_period_start"),
						instant(row, "current_period_end"),
						row.getTimestamp("created_at").toInstant()))
				.optional()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SUBSCRIPTION_NOT_FOUND", "Subscription was not found"));

		var payments = jdbc.sql("""
				select pt.id, pt.subscription_id, pt.target_plan_version_id, v.plan_code, v.pricing_policy_version,
				 pt.purpose, pt.payment_provider, pt.status, pt.amount_minor, pt.currency,
				 pt.created_at, pt.paid_at, pt.failed_at
				from payment_transaction pt
				join subscription_plan_version v on v.id=pt.target_plan_version_id
				where pt.subscription_id = :subscriptionId
				order by pt.created_at desc
				""").param("subscriptionId", subscriptionId)
				.query((row, ignored) -> paymentItem(row))
				.list();

		var credits = jdbc.sql("""
				select c.id, c.period_id, c.ordinal, c.state, p.credit_allocation_minor, c.appointment_id, c.created_at
				from service_credit c
				join service_credit_period p on p.id=c.period_id
				where (p.source = 'PAID' and p.source_reference = :subIdText)
				   or exists (
				       select 1 from subscription_upgrade_credit uc
				       join subscription_upgrade u on u.id = uc.upgrade_id
				       where uc.credit_id = c.id and u.subscription_id = :subscriptionId
				   )
				order by p.period_start desc, c.ordinal asc
				""").param("subIdText", subscriptionId.toString()).param("subscriptionId", subscriptionId)
				.query((row, ignored) -> new AdminSubscriptionDetailResponse.CreditItem(
						row.getObject("id", UUID.class),
						row.getObject("period_id", UUID.class),
						row.getInt("ordinal"),
						row.getString("state"),
						row.getLong("credit_allocation_minor"),
						row.getObject("appointment_id", UUID.class),
						row.getTimestamp("created_at").toInstant()))
				.list();

		var upgrades = jdbc.sql("""
				select id, from_plan_version_id, to_plan_version_id, offset_minor, amount_due_minor,
				 status, quoted_at, applied_at
				from subscription_upgrade
				where subscription_id = :subscriptionId
				order by quoted_at desc
				""").param("subscriptionId", subscriptionId)
				.query((row, ignored) -> new AdminSubscriptionDetailResponse.UpgradeItem(
						row.getObject("id", UUID.class),
						row.getObject("from_plan_version_id", UUID.class),
						row.getObject("to_plan_version_id", UUID.class),
						row.getLong("offset_minor"),
						row.getLong("amount_due_minor"),
						row.getString("status"),
						row.getTimestamp("quoted_at").toInstant(),
						instant(row, "applied_at")))
				.list();

		return new AdminSubscriptionDetailResponse(
				sub.id(),
				sub.userId(),
				sub.planVersionId(),
				sub.planCode(),
				sub.pricingPolicyVersion(),
				sub.status(),
				sub.currentPeriodStart(),
				sub.currentPeriodEnd(),
				sub.createdAt(),
				payments,
				credits,
				upgrades);
	}

	public static AdminPaymentResponse.Item paymentItem(ResultSet row) throws SQLException {
		return new AdminPaymentResponse.Item(
				row.getObject("id", UUID.class),
				row.getObject("subscription_id", UUID.class),
				row.getObject("target_plan_version_id", UUID.class),
				row.getString("plan_code"),
				row.getString("pricing_policy_version"),
				row.getString("purpose"),
				row.getString("payment_provider"),
				row.getString("status"),
				row.getLong("amount_minor"),
				row.getString("currency"),
				row.getTimestamp("created_at").toInstant(),
				instant(row, "paid_at"),
				instant(row, "failed_at"));
	}

	private static Instant instant(ResultSet row, String column) throws SQLException {
		var value = row.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}

	private record SubHeader(
			UUID id,
			UUID userId,
			UUID planVersionId,
			String planCode,
			String pricingPolicyVersion,
			String status,
			Instant currentPeriodStart,
			Instant currentPeriodEnd,
			Instant createdAt) {
	}
}
