package com.mentalbridge.identity.authentication;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface FederatedIdentityRepository extends JpaRepository<FederatedIdentityEntity, UUID> {

	@Query("select link from FederatedIdentityEntity link where link.provider = :provider and link.subject = :subject")
	Optional<FederatedIdentityEntity> findByProviderAndSubject(@Param("provider") String provider,
			@Param("subject") String subject);

	@Modifying
	@Query("delete from FederatedIdentityEntity link where link.accountId = :accountId")
	void deleteByAccountId(@Param("accountId") UUID accountId);

}
