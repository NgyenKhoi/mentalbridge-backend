package com.mentalbridge.community.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import com.mentalbridge.community.feed.CommunityChatProfiles;
import com.mentalbridge.community.feed.CommunityMemberService;
import com.mentalbridge.community.feed.CommunityResponses;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class CommunityCircleServiceTests {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ChatAccess access = mock(ChatAccess.class);
    private final CommunityMemberService identities = mock(CommunityMemberService.class);
    private final CommunityCircleService circles = new CommunityCircleService(new CommunityCircleRepository(db), access, mock(ChatCrypto.class), identities,
            mock(CommunityChatProfiles.class), mock(ChatAccountAuthorizer.class), new FriendshipProperties(true), mock(ChatProperties.class));
    private final UUID subject = UUID.randomUUID();
    private final UUID invitee = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID circle = UUID.randomUUID();

    @BeforeEach
    void pendingInvitationFromAVisibleOwnerWhoIsNoLongerAFriend() {
        when(access.actor(subject)).thenReturn(new CommunityChatProfiles.Profile(invitee, subject, "Mầm xanh", true, null, null));
        when(access.friends(invitee, owner)).thenReturn(false);
        when(identities.visibleProfile(invitee, owner)).thenReturn(Optional.of(
                new CommunityResponses.Author(owner, "Chủ nhóm", null, CommunityResponses.AuthorState.ACTIVE, null)));
        when(db.queryForList(contains("from community_circle where"), eq(circle))).thenReturn(List.of(Map.of("owner_profile_id", owner)));
        when(db.queryForList(contains("select state,inviter_profile_id"), eq(circle), eq(invitee)))
                .thenReturn(List.of(Map.of("state", "PENDING", "inviter_profile_id", owner)));
    }

    @Test
    void declineSucceedsAfterTheFriendshipEnded() {
        circles.decide(subject, circle, "DECLINE");
        verify(db).update(contains("update community_circle_member set state=?"), eq("DECLINED"), eq(circle), eq(invitee));
    }

    @Test
    void acceptStillRequiresTheFriendship() {
        assertThatThrownBy(() -> circles.decide(subject, circle, "ACCEPT"))
                .isInstanceOfSatisfying(ChatException.class, e -> assertThat(e.status).isEqualTo(404));
        verify(db, never()).update(anyString(), any(Object[].class));
    }
}
