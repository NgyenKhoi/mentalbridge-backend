package com.mentalbridge.consultation.discovery;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.mentalbridge.consultation.appointment.AppointmentModality;
import com.mentalbridge.consultation.specialist.SupportArea;

@Repository
class DiscoveryRepository {

	private final JdbcClient jdbc;

	DiscoveryRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** One row per approved profile and open slot (slot columns null when none); null filters mean "any". */
	List<DiscoveryRow> findApprovedProfiles(Instant from, Instant to, AppointmentModality modality,
			boolean videoEnabled, int slotLimit, UUID specialistAccountId, SupportArea supportArea) {
		return jdbc.sql("""
				select p.account_id, p.display_name, p.biography, p.years_experience, p.timezone,
				 (select string_agg(sa.support_area, ',' order by sa.support_area)
				  from specialist_profile_support_area sa where sa.specialist_account_id=p.account_id) support_areas,
				 (select string_agg(pl.language_tag, ',' order by pl.language_tag)
				  from specialist_profile_language pl where pl.specialist_account_id=p.account_id) languages,
				 slot.id slot_id, slot.start_at, slot.end_at, slot.timezone slot_timezone,
				 slot.modality, slot.version slot_version,
				 rating.rating_count, rating.rating_sum
				from specialist_profile p
				left join specialist_rating_aggregate rating on rating.specialist_account_id=p.account_id
				left join lateral (
				 select s.id, s.start_at, s.end_at, s.timezone, s.modality, s.version
				 from availability_slot s
				 where s.specialist_account_id=p.account_id and s.status='ACTIVE'
				 and s.end_at>:from and s.start_at<:to
				 and (:modalityFiltered=false or s.modality=:modality)
				 and (s.modality<>'IN_APP_VIDEO' or :videoEnabled)
				 and not exists (
				  select 1 from appointment a where a.availability_slot_id=s.id
				  and a.status in (:blockingStatuses)
				 )
				 order by s.start_at, s.id limit :slotLimit
				) slot on true
				where p.approval_status='APPROVED'
				and (:specialistFiltered=false or p.account_id=:specialistAccountId)
				and (:supportAreaFiltered=false or exists (
				 select 1 from specialist_profile_support_area filter_area
				 where filter_area.specialist_account_id=p.account_id and filter_area.support_area=:supportArea
				))
				order by p.account_id, slot.start_at, slot.id
				""").param("from", database(from)).param("to", database(to))
				.param("blockingStatuses", com.mentalbridge.consultation.appointment.AppointmentService.SLOT_BLOCKING_STATUSES)
				.param("modalityFiltered", modality != null)
				.param("modality", modality == null ? AppointmentModality.IN_APP_CHAT.name() : modality.name())
				.param("videoEnabled", videoEnabled).param("slotLimit", slotLimit)
				.param("specialistFiltered", specialistAccountId != null)
				.param("specialistAccountId", specialistAccountId == null ? new UUID(0, 0) : specialistAccountId)
				.param("supportAreaFiltered", supportArea != null)
				.param("supportArea", supportArea == null ? SupportArea.DEPRESSIVE_SYMPTOMS.name()
						: supportArea.name())
				.query((row, ignored) -> new DiscoveryRow(row.getObject("account_id", UUID.class),
						row.getString("display_name"), row.getString("biography"), row.getInt("years_experience"),
						row.getString("timezone"), row.getString("support_areas"), row.getString("languages"),
						row.getObject("slot_id", UUID.class), instant(row, "start_at"), instant(row, "end_at"),
						row.getString("slot_timezone"), row.getString("modality"), row.getObject("slot_version", Long.class),
						row.getObject("rating_count", Long.class), row.getObject("rating_sum", Long.class)))
				.list();
	}

	private OffsetDateTime database(Instant instant) { return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC); }

	private Instant instant(ResultSet row, String name) throws SQLException {
		var timestamp = row.getTimestamp(name);
		return timestamp == null ? null : timestamp.toInstant();
	}

	record DiscoveryRow(UUID accountId, String displayName, String bio, int yearsOfExperience, String timezone,
			String supportAreas, String languages, UUID slotId, Instant startAt, Instant endAt, String slotTimezone,
			String modality, Long slotVersion, Long ratingCount, Long ratingSum) { }
}
