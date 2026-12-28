package com.mentalbridge.community.feed;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.mentalbridge.community.shared.CommunityApiException;

class CommunityCommentReactionServiceTests {

	private final CommunityProfileRepository profiles = mock(CommunityProfileRepository.class);
	private final CommunityCommentReactionService service = new CommunityCommentReactionService(profiles,
			mock(CommunityPostRepository.class), mock(CommunityCommentRepository.class),
			mock(CommunityCommentReactionRepository.class), mock(CommunityInteractionEventPolicy.class));

	@Test
	void reactionByAUserWithoutAProfileCreatesItWithTheDefaultDisplayName() {
		var subject = UUID.randomUUID();
		when(profiles.findByAccountSubjectForUpdate(subject)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> service.put(subject, UUID.randomUUID(), CommunityPostReactionEntity.Reaction.values()[0]))
				.isInstanceOf(CommunityApiException.class);

		verify(profiles).createIfAbsent(any(UUID.class), eq(subject), eq(CommunityProfileService.DEFAULT_DISPLAY_NAME), any());
	}
}
