package com.mentalbridge.community.feed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.hibernate.engine.spi.EntityKey;
import org.hibernate.stat.SessionStatistics;
import org.junit.jupiter.api.Test;

class CommunityChatProfilesTests {

	private final CommunityProfileRepository repository = mock(CommunityProfileRepository.class);
	private final EntityManager entityManager = mock(EntityManager.class);
	private final CommunityChatProfiles profiles = new CommunityChatProfiles(repository, Clock.systemUTC(), entityManager);

	@Test
	void lockingRereadsOnlyProfilesTheTransactionHadAlreadyLoaded() {
		var stale = profile();
		var fresh = profile();
		var ids = List.of(stale.id(), fresh.id());
		var key = mock(EntityKey.class);
		when(key.getEntityName()).thenReturn(CommunityProfileEntity.class.getName());
		when(key.getIdentifier()).thenReturn(stale.id());
		var statistics = mock(SessionStatistics.class);
		doReturn(Set.of(key)).when(statistics).getEntityKeys();
		var session = mock(Session.class);
		when(session.getStatistics()).thenReturn(statistics);
		when(entityManager.unwrap(Session.class)).thenReturn(session);
		when(repository.lockChatProfiles(any())).thenReturn(List.of(stale, fresh));

		assertThat(profiles.lock(ids)).extracting(CommunityChatProfiles.Profile::id).containsExactly(stale.id(), fresh.id());

		verify(entityManager).refresh(stale);
		verify(entityManager, never()).refresh(fresh);
	}

	private static CommunityProfileEntity profile() {
		return new CommunityProfileEntity(UUID.randomUUID(), UUID.randomUUID(), "Mẫu", null, Instant.EPOCH);
	}
}
