package com.mentalbridge.community.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import com.mentalbridge.community.feed.CommunityChatProfiles;
import com.mentalbridge.community.feed.CommunityChatProfiles.Profile;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ChatGroupAccessTests {
    private final CommunityChatProfiles profiles = mock(CommunityChatProfiles.class);
    private final ChatMembershipRepository members = mock(ChatMembershipRepository.class);
    private final ChatConversationRepository conversations = mock(ChatConversationRepository.class);
    private final ChatPrivacyRepository privacy = mock(ChatPrivacyRepository.class);
    private final ChatGroupAccess access = new ChatGroupAccess(profiles, members, conversations, privacy,
            mock(ChatAccountAuthorizer.class), mock(ChatCrypto.class), mock(EntityManager.class),
            mock(ChatMessageRepository.class), Clock.systemUTC());
    private final ChatConversationEntity group = new ChatConversationEntity(null, null, Instant.EPOCH);
    private final Map<UUID, Profile> known = new LinkedHashMap<>();
    private final Set<UUID> restricted = new HashSet<>();
    private final Set<UUID> blocked = new HashSet<>();
    private final Set<UUID> suspended = new HashSet<>();
    private final UUID actor = member(true);

    @BeforeEach
    void currentState() {
        group.kind = "GROUP";
        when(conversations.lock(group.id)).thenReturn(Optional.of(group));
        when(profiles.lock(anyCollection())).thenAnswer(call -> List.copyOf(known.values()));
        when(members.findByConversationIdAndDepartedAtIsNullOrderById(group.id)).thenAnswer(call -> known.keySet().stream()
                .map(id -> new ChatMembershipEntity(group, id, "MEMBER", Instant.EPOCH)).toList());
        when(privacy.restricted(anyList())).thenAnswer(call -> call.<List<UUID>>getArgument(0).stream().anyMatch(restricted::contains));
        when(privacy.restrictedAmong(anyCollection())).thenAnswer(call -> among(call.getArgument(0), restricted));
        when(privacy.blocked(eq(actor), any())).thenAnswer(call -> blocked.contains(call.<UUID>getArgument(1)));
        when(privacy.blockedPeers(eq(actor), anyCollection())).thenAnswer(call -> among(call.getArgument(1), blocked));
    }

    @Test
    void onlyActiveUnrestrictedUnblockedMembersAreVisible() {
        var plain = member(true); var left = member(false);
        var restrictedPeer = member(true); restricted.add(restrictedPeer);
        var blockedPeer = member(true); blocked.add(blockedPeer);
        var suspendedPeer = member(true); suspended.add(suspendedPeer);
        var context = lock();
        assertThat(Stream.concat(known.keySet().stream(), Stream.of(UUID.randomUUID())).filter(id -> access.visible(context, id)))
                .containsExactly(actor, plain);
        assertThat(context.eligible()).containsOnlyKeys(actor, plain, blockedPeer);
        for (var hidden : List.of(left, restrictedPeer, blockedPeer, suspendedPeer))
            assertThat(access.peer(context, hidden)).isEqualTo(ChatModels.Peer.unavailable());
    }

    @Test
    void aRestrictedActorIsRejectedBeforeTheGroupIsLocked() {
        member(true); restricted.add(actor);
        assertThatThrownBy(this::lock).isInstanceOfSatisfying(ChatException.class, e -> assertThat(e.status).isEqualTo(404));
        verify(conversations, never()).lock(any());
    }

    @Test
    void privacyReadsDoNotGrowWithTheGroup() {
        assertThat(privacyReads(2)).isEqualTo(privacyReads(28));
    }

    private int privacyReads(int added) {
        for (int index = 0; index < added; index++) member(true);
        clearInvocations(privacy);
        var context = lock();
        known.keySet().forEach(id -> access.visible(context, id));
        return mockingDetails(privacy).getInvocations().size();
    }
    private ChatGroupAccess.Context lock() {
        return access.lock(group.id, new ChatGroupAccess.Authorization(actor, List.copyOf(known.keySet()),
                known.keySet().stream().filter(id -> !suspended.contains(id)).collect(Collectors.toSet())), true);
    }
    private UUID member(boolean active) {
        var id = UUID.randomUUID();
        known.put(id, new Profile(id, UUID.randomUUID(), "Mẫu", active, null, null));
        return id;
    }
    private static Set<UUID> among(Collection<UUID> asked, Set<UUID> matching) {
        return asked.stream().filter(matching::contains).collect(Collectors.toSet());
    }
}
