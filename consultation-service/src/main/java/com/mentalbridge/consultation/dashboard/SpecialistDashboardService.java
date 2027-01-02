package com.mentalbridge.consultation.dashboard;

import static com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.DataState.AVAILABLE;
import static com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.DataState.BLOCKED;
import static com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.DataState.EMPTY;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.ActionItem;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.ActionType;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.AppointmentCollection;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.AppointmentItem;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.AvailabilityCollection;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.AvailabilityItem;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.DataState;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.NextAppointment;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.OperationalStatus;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.Profile;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardResponse.RatingAggregate;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardRepository.AppointmentRow;
import com.mentalbridge.consultation.dashboard.SpecialistDashboardRepository.ProfileRow;

@Service
public class SpecialistDashboardService {

	private static final String SOURCE = "CONSULTATION";
	private static final int ITEM_LIMIT = 5;

	private final SpecialistDashboardRepository repository;
	private final Clock clock;

	public SpecialistDashboardService(SpecialistDashboardRepository repository, Clock clock) {
		this.repository = repository;
		this.clock = clock;
	}

	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public SpecialistDashboardResponse dashboard(UUID specialistId) {
		var now = clock.instant();
		var profile = repository.findProfile(specialistId).orElse(null);
		if (profile == null) return blocked(now, null, OperationalStatus.PROFILE_REQUIRED,
				ActionType.COMPLETE_PROFILE);

		var operationalStatus = operationalStatus(profile.approvalStatus());
		if (operationalStatus != OperationalStatus.READY) {
			return blocked(now, profile, operationalStatus, blockedAction(operationalStatus));
		}

		var zone = ZoneId.of(profile.timezone());
		var localDate = LocalDate.ofInstant(now, zone);
		var startOfDay = localDate.atStartOfDay(zone).toInstant();
		var endOfDay = localDate.plusDays(1).atStartOfDay(zone).toInstant();
		var today = appointments(repository.todayAppointments(specialistId, now, startOfDay, endOfDay, ITEM_LIMIT), now);
		var pending = appointments(repository.pendingAppointments(specialistId, now, ITEM_LIMIT), now);
		var next = nextAppointment(specialistId, now);
		var availability = availability(specialistId, now);
		var rating = rating(specialistId, now);
		var actions = new ArrayList<ActionItem>();
		if (pending.count() > 0) {
			actions.add(new ActionItem(SOURCE, now, ActionType.REVIEW_APPOINTMENT_REQUESTS, pending.count()));
		}
		if (availability.count() == 0) {
			actions.add(new ActionItem(SOURCE, now, ActionType.PUBLISH_AVAILABILITY, 1));
		}

		return new SpecialistDashboardResponse(SOURCE, now, OperationalStatus.READY,
				new Profile(SOURCE, now, AVAILABLE, profile.displayName(), profile.timezone(), profile.approvalStatus()),
				rating,
				new AppointmentCollection(SOURCE, now, state(today.items()), today.count(), localDate,
						profile.timezone(), today.items()),
				new AppointmentCollection(SOURCE, now, state(pending.items()), pending.count(), null,
						profile.timezone(), pending.items()),
				next, availability, List.copyOf(actions));
	}

	private SpecialistDashboardResponse blocked(Instant now, ProfileRow profile,
			OperationalStatus status, ActionType action) {
		var profileState = profile == null ? EMPTY : AVAILABLE;
		var profileProjection = new Profile(SOURCE, now, profileState,
				profile == null ? null : profile.displayName(), profile == null ? null : profile.timezone(),
				profile == null ? null : profile.approvalStatus());
		var appointments = new AppointmentCollection(SOURCE, now, BLOCKED, 0, null,
				profile == null ? null : profile.timezone(), List.of());
		return new SpecialistDashboardResponse(SOURCE, now, status, profileProjection,
				new RatingAggregate(SOURCE, now, BLOCKED, null, 0), appointments,
				appointments, new NextAppointment(SOURCE, now, BLOCKED, null),
				new AvailabilityCollection(SOURCE, now, BLOCKED, 0, List.of()),
				List.of(new ActionItem(SOURCE, now, action, 1)));
	}

	private RatingAggregate rating(UUID specialistId, Instant now) {
		var row = repository.findRatingAggregate(specialistId).orElse(null);
		if (row == null) return new RatingAggregate(SOURCE, now, EMPTY, null, 0);
		var average = BigDecimal.valueOf(row.sum()).divide(BigDecimal.valueOf(row.count()), 2,
				RoundingMode.HALF_UP);
		return new RatingAggregate(SOURCE, now, AVAILABLE, average, row.count());
	}

	private AppointmentRows appointments(SpecialistDashboardRepository.AppointmentRows rows, Instant now) {
		return new AppointmentRows(rows.count(), rows.items().stream().map(row -> appointment(row, now)).toList());
	}

	private NextAppointment nextAppointment(UUID specialistId, Instant now) {
		var item = repository.findNextAppointment(specialistId, now).map(row -> appointment(row, now)).orElse(null);
		return new NextAppointment(SOURCE, now, item == null ? EMPTY : AVAILABLE, item);
	}

	private AvailabilityCollection availability(UUID specialistId, Instant now) {
		var rows = repository.openAvailability(specialistId, now, ITEM_LIMIT);
		var items = rows.items().stream().map(row -> new AvailabilityItem(SOURCE, now, row.id(), row.modality(),
				row.startAt(), row.endAt(), row.timezone())).toList();
		return new AvailabilityCollection(SOURCE, now, state(items), rows.count(), items);
	}

	private AppointmentItem appointment(AppointmentRow row, Instant asOf) {
		return new AppointmentItem(SOURCE, asOf, row.id(), row.status(), row.modality(), row.scheduledStartAt(),
				row.scheduledEndAt(), row.displayTimezone(), row.decisionDeadlineAt());
	}

	private DataState state(List<?> items) {
		return items.isEmpty() ? EMPTY : AVAILABLE;
	}

	private OperationalStatus operationalStatus(String approvalStatus) {
		return switch (approvalStatus) {
			case "APPROVED" -> OperationalStatus.READY;
			case "PENDING" -> OperationalStatus.PENDING_APPROVAL;
			case "REJECTED" -> OperationalStatus.PROFILE_REJECTED;
			case "SUSPENDED" -> OperationalStatus.SUSPENDED;
			default -> OperationalStatus.SUSPENDED;
		};
	}

	private ActionType blockedAction(OperationalStatus status) {
		return switch (status) {
			case PROFILE_REQUIRED -> ActionType.COMPLETE_PROFILE;
			case PENDING_APPROVAL -> ActionType.AWAIT_PROFILE_APPROVAL;
			case PROFILE_REJECTED -> ActionType.UPDATE_REJECTED_PROFILE;
			case SUSPENDED, READY -> ActionType.CONTACT_SUPPORT;
		};
	}

	private record AppointmentRows(int count, List<AppointmentItem> items) {
	}
}
