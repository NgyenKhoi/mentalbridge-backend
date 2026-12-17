package com.mentalbridge.care.assessment;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.UuidGenerator;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "anonymous_assessment_session")
class AnonymousAssessmentSessionEntity {

	@Id
	@GeneratedValue
	@UuidGenerator
	private UUID id;

	private String tokenHash;

	private Instant expiresAt;

	private Instant closedAt;

	private Instant createdAt;

	private UUID claimedByUserId;

	private Instant claimedAt;

	private UUID claimedScreeningEpisodeId;

	protected AnonymousAssessmentSessionEntity() {
	}

	AnonymousAssessmentSessionEntity(String tokenHash, Instant createdAt, Instant expiresAt) {
		this.tokenHash = tokenHash;
		this.createdAt = createdAt;
		this.expiresAt = expiresAt;
	}

	UUID id() {
		return id;
	}

	String tokenHash() {
		return tokenHash;
	}

	Instant expiresAt() {
		return expiresAt;
	}

	UUID claimedByUserId() {
		return claimedByUserId;
	}

	UUID claimedScreeningEpisodeId() {
		return claimedScreeningEpisodeId;
	}

	void claim(UUID userId, UUID screeningEpisodeId, Instant now) {
		claimedByUserId = userId;
		claimedScreeningEpisodeId = screeningEpisodeId;
		claimedAt = now;
		closedAt = now;
	}

	boolean unavailableAt(Instant now) {
		return closedAt != null || !expiresAt.isAfter(now);
	}

	void recordActivity(Instant now, java.time.Duration inactivityTtl, java.time.Duration maximumLifetime) {
		var absoluteDeadline = createdAt.plus(maximumLifetime);
		var nextDeadline = now.plus(inactivityTtl);
		expiresAt = nextDeadline.isBefore(absoluteDeadline) ? nextDeadline : absoluteDeadline;
	}
}
