package com.mentalbridge.care.consultationbrief;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.mentalbridge.care.consultationbrief.ConsultationBriefRepository.AccessRow;
import com.mentalbridge.care.profile.UserProfileRepository;

@Service
public class SpecialistClientContinuityService {

	private final AppointmentContextClient appointments;
	private final UserProfileRepository profiles;
	private final ConsultationBriefRepository briefs;
	private final TransactionTemplate transactions;
	private final Clock clock;

	public SpecialistClientContinuityService(AppointmentContextClient appointments, UserProfileRepository profiles,
			ConsultationBriefRepository briefs, TransactionTemplate transactions, Clock clock) {
		this.appointments = appointments;
		this.profiles = profiles;
		this.briefs = briefs;
		this.transactions = transactions;
		this.clock = clock;
	}

	public ListView list(UUID specialistId, String bearerToken, UUID correlationId) {
		var relationships = appointments.clientRelationships(bearerToken, correlationId);
		return transactions.execute(status -> compose(specialistId, correlationId, relationships));
	}

	private ListView compose(UUID specialistId, UUID correlationId,
			SpecialistClientRelationshipProjection relationships) {
		var now = clock.instant();
		var items = relationships.items().stream().map(relationship -> {
			var name = profiles.findDisplayNameByAccountId(relationship.userAccountId())
					.orElse("Người dùng MentalBridge");
			var access = access(relationship, specialistId, now);
			audit(relationship.appointmentId(), access.grantId(), specialistId, correlationId,
					"CONTINUITY_LIST_READ", now);
			return new Item(relationship.appointmentId(), relationship.userAccountId(), name,
					relationship.status(), relationship.modality(), relationship.scheduledStartAt(),
					relationship.scheduledEndAt(), relationship.appointmentVersion(), access.state(),
					access.snapshotVersion(), access.accessStartAt(), access.accessEndAt());
		}).toList();
		return new ListView(items, items.size(), relationships.generatedAt(), relationships.recentSince(),
				relationships.policyVersion());
	}

	private Access access(SpecialistClientRelationshipProjection.Item relationship, UUID specialistId,
			Instant now) {
		var value = briefs.findContinuityAccess(relationship.appointmentId(), relationship.userAccountId(),
				specialistId);
		if (value == null || value.grantId() == null) return Access.none("NOT_SHARED");
		if (!"ACTIVE".equals(value.grantStatus()) || "DELETED".equals(value.briefStatus())
				|| value.deletedAt() != null) return Access.from(value, "REVOKED");
		if (!relationship.scheduledStartAt().equals(value.appointmentStartAt())
				|| !relationship.scheduledEndAt().equals(value.appointmentEndAt())) return Access.from(value, "STALE");
		if (!List.of("CONFIRMED", "IN_PROGRESS").contains(relationship.status())) {
			return Access.from(value, "UNAVAILABLE");
		}
		if (now.isBefore(value.accessStartAt())) return Access.from(value, "TOO_EARLY");
		if (now.isAfter(value.accessEndAt())) return Access.from(value, "EXPIRED");
		return Access.from(value, "AVAILABLE");
	}

	private void audit(UUID appointmentId, UUID grantId, UUID specialistId, UUID correlationId,
			String reason, Instant now) {
		briefs.insertSpecialistReadAudit(appointmentId, grantId, specialistId, correlationId, reason, now);
	}

	public record Item(UUID appointmentId, UUID userAccountId, String userDisplayName, String status,
			String modality, Instant scheduledStartAt, Instant scheduledEndAt, long appointmentVersion,
			String briefAccessState, Long briefSnapshotVersion, Instant briefAccessStartAt,
			Instant briefAccessEndAt) { }
	public record ListView(List<Item> items, int count, Instant generatedAt, Instant recentSince,
			String policyVersion) { }
	private record Access(UUID grantId, String state, Long snapshotVersion, Instant accessStartAt,
			Instant accessEndAt) {
		static Access none(String state) { return new Access(null, state, null, null, null); }
		static Access from(AccessRow row, String state) {
			return new Access(row.grantId(), state, row.snapshotVersion(), row.accessStartAt(), row.accessEndAt());
		}
	}
}
