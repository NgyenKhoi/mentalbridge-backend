package com.mentalbridge.consultation.analytics;

import static com.mentalbridge.consultation.analytics.SpecialistAnalyticsResponse.DataState.AVAILABLE;
import static com.mentalbridge.consultation.analytics.SpecialistAnalyticsResponse.DataState.BLOCKED;
import static com.mentalbridge.consultation.analytics.SpecialistAnalyticsResponse.DataState.EMPTY;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.analytics.SpecialistAnalyticsResponse.AppointmentMetrics;
import com.mentalbridge.consultation.analytics.SpecialistAnalyticsResponse.AvailabilityMetrics;
import com.mentalbridge.consultation.analytics.SpecialistAnalyticsResponse.DataState;
import com.mentalbridge.consultation.analytics.SpecialistAnalyticsResponse.FinancialMetrics;
import com.mentalbridge.consultation.analytics.SpecialistAnalyticsResponse.OperationalStatus;
import com.mentalbridge.consultation.analytics.SpecialistAnalyticsResponse.Period;
import com.mentalbridge.consultation.analytics.SpecialistAnalyticsResponse.RatingMetrics;
import com.mentalbridge.consultation.shared.ApiException;

@Service
public class SpecialistAnalyticsService {

	private static final String SOURCE = "CONSULTATION";
	private static final Duration DEFAULT_PERIOD = Duration.ofDays(30);
	private static final Duration MAXIMUM_PERIOD = Duration.ofDays(366);
	private static final Duration CLOCK_SKEW_TOLERANCE = Duration.ofSeconds(30);

	private final SpecialistAnalyticsRepository repository;
	private final Clock clock;

	public SpecialistAnalyticsService(SpecialistAnalyticsRepository repository, Clock clock) {
		this.repository = repository;
		this.clock = clock;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public SpecialistAnalyticsResponse analytics(UUID specialistId, Instant requestedFrom, Instant requestedTo) {
		var now = clock.instant();
		var period = period(requestedFrom, requestedTo, now);
		var profile = repository.findProfile(specialistId).orElse(null);
		var operationalStatus = operationalStatus(profile == null ? null : profile.approvalStatus());
		if (profile == null || !readable(profile.approvalStatus())) {
			return blocked(now, operationalStatus, period, profile == null ? "UTC" : profile.timezone());
		}

		var explicitPeriod = new Period(period.from(), period.to(), profile.timezone());
		return new SpecialistAnalyticsResponse(SOURCE, now, operationalStatus, explicitPeriod,
				availability(specialistId, period, now), appointments(specialistId, period, now),
				rating(specialistId, now), financials(specialistId, period, now));
	}

	private QueryPeriod period(Instant requestedFrom, Instant requestedTo, Instant now) {
		if ((requestedFrom == null) != (requestedTo == null)) {
			throw invalidPeriod("Both from and to are required when filtering analytics");
		}
		var from = requestedFrom == null ? now.minus(DEFAULT_PERIOD) : requestedFrom;
		var requestedEnd = requestedTo == null ? now : requestedTo;
		if (requestedEnd.isAfter(now.plus(CLOCK_SKEW_TOLERANCE))) {
			throw invalidPeriod("Analytics to cannot be after the current server time");
		}
		var to = requestedEnd.isAfter(now) ? now : requestedEnd;
		if (!from.isBefore(to)) throw invalidPeriod("Analytics from must be before to");
		if (Duration.between(from, to).compareTo(MAXIMUM_PERIOD) > 0) {
			throw invalidPeriod("Analytics period cannot exceed 366 days");
		}
		return new QueryPeriod(from, to);
	}

	private AvailabilityMetrics availability(UUID specialistId, QueryPeriod period, Instant now) {
		var row = repository.availability(specialistId, period.from(), period.to());
		var unused = row.published() - row.utilized();
		var rate = row.published() == 0 ? null : BigDecimal.valueOf(row.utilized())
				.multiply(BigDecimal.valueOf(100)).divide(BigDecimal.valueOf(row.published()), 2, RoundingMode.HALF_UP);
		return new AvailabilityMetrics(SOURCE, now, state(row.published()), row.published(), row.utilized(), unused, rate);
	}

	private AppointmentMetrics appointments(UUID specialistId, QueryPeriod period, Instant now) {
		var lifecycle = repository.lifecycle(specialistId, period.from(), period.to());
		var noShows = repository.noShows(specialistId, period.from(), period.to());
		var total = lifecycle.total() + noShows.total();
		return new AppointmentMetrics(SOURCE, now, state(total), lifecycle.requested(), lifecycle.accepted(),
				lifecycle.rejected(), lifecycle.expired(), lifecycle.cancelled(), lifecycle.rescheduled(),
				lifecycle.completed(), noShows.user(), noShows.specialist(), noShows.both());
	}

	private RatingMetrics rating(UUID specialistId, Instant now) {
		var row = repository.findRatingAggregate(specialistId).orElse(null);
		if (row == null) return new RatingMetrics(SOURCE, now, EMPTY, null, 0L);
		var average = BigDecimal.valueOf(row.sum()).divide(BigDecimal.valueOf(row.count()), 2, RoundingMode.HALF_UP);
		return new RatingMetrics(SOURCE, now, AVAILABLE, average, row.count());
	}

	private FinancialMetrics financials(UUID specialistId, QueryPeriod period, Instant now) {
		var row = repository.financials(specialistId, period.from(), period.to());
		var financialState = row.earned() == 0 && row.paid() == 0 ? EMPTY : AVAILABLE;
		return new FinancialMetrics(SOURCE, now, financialState, "VND", row.earned(), row.paid());
	}

	private SpecialistAnalyticsResponse blocked(Instant now, OperationalStatus status,
			QueryPeriod period, String timezone) {
		var blockedAvailability = new AvailabilityMetrics(SOURCE, now, BLOCKED, null, null, null, null);
		var blockedAppointments = new AppointmentMetrics(SOURCE, now, BLOCKED, null, null, null, null, null,
				null, null, null, null, null);
		var blockedRating = new RatingMetrics(SOURCE, now, BLOCKED, null, null);
		var blockedFinancials = new FinancialMetrics(SOURCE, now, BLOCKED, null, null, null);
		return new SpecialistAnalyticsResponse(SOURCE, now, status, new Period(period.from(), period.to(), timezone),
				blockedAvailability, blockedAppointments, blockedRating, blockedFinancials);
	}

	private OperationalStatus operationalStatus(String approvalStatus) {
		if (approvalStatus == null) return OperationalStatus.PROFILE_REQUIRED;
		return switch (approvalStatus) {
			case "APPROVED" -> OperationalStatus.READY;
			case "PENDING" -> OperationalStatus.PENDING_APPROVAL;
			case "REJECTED" -> OperationalStatus.PROFILE_REJECTED;
			case "SUSPENDED" -> OperationalStatus.SUSPENDED;
			default -> OperationalStatus.SUSPENDED;
		};
	}

	private boolean readable(String approvalStatus) {
		return approvalStatus.equals("APPROVED") || approvalStatus.equals("SUSPENDED");
	}

	private DataState state(long count) {
		return count == 0 ? EMPTY : AVAILABLE;
	}

	private ApiException invalidPeriod(String message) {
		return new ApiException(HttpStatus.BAD_REQUEST, "SPECIALIST_ANALYTICS_PERIOD_INVALID", message);
	}

	private record QueryPeriod(Instant from, Instant to) { }
}
