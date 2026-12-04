package com.mentalbridge.identity.authentication;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "federated_identity")
public class FederatedIdentityEntity {

	@Id
	private UUID id;

	@Column(name = "account_id", nullable = false, updatable = false)
	private UUID accountId;

	@Column(nullable = false, updatable = false, length = 32)
	private String provider;

	@Column(nullable = false, updatable = false, length = 255)
	private String subject;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	protected FederatedIdentityEntity() {
	}

	public FederatedIdentityEntity(UUID accountId, String provider, String subject, Instant createdAt) {
		this.id = UUID.randomUUID();
		this.accountId = accountId;
		this.provider = provider;
		this.subject = subject;
		this.createdAt = createdAt;
	}

	public UUID accountId() {
		return accountId;
	}

}
