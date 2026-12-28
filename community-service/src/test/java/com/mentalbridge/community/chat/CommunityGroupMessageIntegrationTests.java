package com.mentalbridge.community.chat;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

class CommunityGroupMessageIntegrationTests extends ChatGroupIntegrationSupport {
    @Autowired ChatGroupTransactions groupTransactions;
    @Autowired ChatGroupAccess groupAccess;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired jakarta.persistence.EntityManagerFactory entityManagers;
    @Autowired com.mentalbridge.community.feed.CommunityChatProfiles chatProfiles;
    @Test
    void groupReadsAndConversationListingUseTheSameStatementCountForASmallAndALargeGroup() throws Exception {
        var group = group(); join(b, group, bp); saved(a, group);
        var small = readStatements(group);
        for (int index = 0; index < 20; index++) fixtureMember(group, profile(UUID.randomUUID()));
        assertThat(readStatements(group)).isEqualTo(small);
    }
    @Test
    void lockingAProfileThatWasAlreadyLoadedReturnsItsCurrentStatus() throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            var active = new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                assertThat(chatProfiles.byId(bp).orElseThrow().active()).isTrue();
                try {
                    executor.submit(() -> jdbc.sql("update community_profile set status = 'DELETED' where id = :id").param("id", bp).update()).get(10, TimeUnit.SECONDS);
                } catch (Exception exception) { throw new AssertionError(exception); }
                return chatProfiles.lock(List.of(ap, bp)).stream().filter(p -> p.id().equals(bp)).findFirst().orElseThrow().active();
            });
            assertThat(active).isFalse();
        }
    }
    private List<Long> readStatements(UUID group) throws Exception {
        var statistics = entityManagers.unwrap(org.hibernate.SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        try {
            var counts = new ArrayList<Long>();
            for (var request : List.of(get(ROOT + "/conversations/{id}", group), get(ROOT + "/conversations/{id}/messages", group),
                    get(ROOT + "/groups/{id}/members", group), get(ROOT + "/conversations"))) {
                statistics.clear();
                mvc.perform(request.with(user(b))).andExpect(status().isOk());
                counts.add(statistics.getPrepareStatementCount());
            }
            return counts;
        } finally { statistics.setStatisticsEnabled(false); }
    }
    @Test
    void invitationAloneCannotReadSendOrAcknowledgeAndOnlyCurrentMemberListsTheGroup() throws Exception {
        var group = group(); var invite = invite(a, group, bp);
        send(b, group, UUID.randomUUID(), UUID.randomUUID(), "Không được ghi").andExpect(status().isNotFound());
        history(b, group, null, 20).andExpect(status().isNotFound());
        conversation(b, group).andExpect(status().isNotFound());
        var before = json(mvc.perform(get(ROOT + "/conversations").with(user(b))).andExpect(status().isOk()));
        assertThat(before.path("items").size()).isZero();
        decide(b, invite, "ACCEPT", 0).andExpect(status().isOk());
        assertThat(json(mvc.perform(get(ROOT + "/conversations").with(user(b))).andExpect(status().isOk())).path("items").size()).isOne();
        assertThat(json(conversation(b, group).andExpect(status().isOk())).path("viewerRole").asText()).isEqualTo("MEMBER");
    }
    @Test
    void personalGroupClearKeepsOtherMembersHistoryAndShowsOnlyLaterVisibleMessages() throws Exception {
        var group = group(); join(b, group, bp);
        saved(a, group); var old = saved(a, group);
        var cursor = json(history(b, group, null, 1).andExpect(status().isOk())).path("nextCursor").asText();

        clear(b, group, UUID.randomUUID()).andExpect(status().isNoContent());

        mvc.perform(get(ROOT + "/conversations").with(user(b))).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        history(b, group, null, 20).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        history(b, group, cursor, 20).andExpect(status().isNotFound());
        history(a, group, null, 20).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2));
        read(b, group, old).andExpect(status().isNotFound());

        var fresh = saved(a, group);
        history(b, group, null, 20).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].messageId").value(fresh.toString()));
        conversation(b, group).andExpect(status().isOk()).andExpect(jsonPath("$.unreadCount").value(1));
    }
    @Test
    void concurrentRetriesCommitOneEncryptedMessageAndExactRecipientFactsWithoutBumpingManagementVersion() throws Exception {
        var group = group(); join(b, group, bp); join(outsider, group, profile(outsider));
        var version = version(group); var key = UUID.randomUUID(); var client = UUID.randomUUID();
        var text = "Tin nhắn nhóm riêng tổng hợp.";
        try (var executor = Executors.newFixedThreadPool(4)) {
            var tasks = java.util.stream.IntStream.range(0, 8).mapToObj(i -> (Callable<Integer>) () -> send(a, group, client, key, text).andReturn().getResponse().getStatus()).toList();
            for (var result : executor.invokeAll(tasks)) assertThat(result.get()).isEqualTo(201);
        }
        assertThat(count("community_chat_message")).isOne(); assertThat(version(group)).isEqualTo(version);
        assertThat(json(conversation(b, group).andExpect(status().isOk())).path("unreadCount").asInt()).isOne();
        assertThat(json(conversation(a, group).andExpect(status().isOk())).path("unreadCount").asInt()).isZero();
        assertThat(jdbc.sql("select content_ciphertext from community_chat_message").query(String.class).single()).doesNotContain(text);
        var facts = jdbc.sql("select event_payload::text from community_chat_outbox where event_payload->'payload'->>'kind' = 'MESSAGE_RECEIVED'").query(String.class).list();
        assertThat(facts).hasSize(2);
        for (var fact : facts) { assertThat(ChatWireContracts.validFact(fact)).isTrue(); assertThat(fact).doesNotContain(text); }
        send(a, group, client, UUID.randomUUID(), "Nội dung khác").andExpect(status().isConflict());
    }
    @Test
    void leaveAndRejoinNeverRestoreEarlierMessagesReadReferencesOrRetryRights() throws Exception {
        var group = group(); join(b, group, bp);
        var client = UUID.randomUUID(); var key = UUID.randomUUID();
        var mine = json(send(b, group, client, key, "Tin trước khi rời").andExpect(status().isCreated()));
        var id = UUID.fromString(mine.path("message").path("messageId").asText());
        var first = saved(a, group); var second = saved(a, group);
        var cursor = json(history(b, group, null, 1).andExpect(status().isOk())).path("nextCursor").asText();
        read(b, group, second).andExpect(status().isOk());
        remove(b, group, bp).andExpect(status().isNoContent());
        history(b, group, null, 20).andExpect(status().isNotFound()); read(b, group, first).andExpect(status().isNotFound());
        send(b, group, client, key, "Tin trước khi rời").andExpect(status().isNotFound());
        join(b, group, bp);
        assertThat(json(history(b, group, null, 20).andExpect(status().isOk())).path("items").size()).isZero();
        assertThat(json(conversation(b, group).andExpect(status().isOk())).path("unreadCount").asInt()).isZero();
        history(b, group, cursor, 20).andExpect(status().isNotFound()); read(b, group, id).andExpect(status().isNotFound());
        read(b, group, second).andExpect(status().isNotFound());
        send(b, group, client, key, "Tin trước khi rời").andExpect(status().isConflict());
        var fresh = saved(a, group); read(b, group, fresh).andExpect(status().isOk());
        assertThat(count("community_chat_membership")).isEqualTo(3);
    }
    @Test
    void blockFiltersBeforeHistoryUnreadPaginationAndMemberProjectionAndUnblockRequiresFreshCursor() throws Exception {
        var group = group(); join(b, group, bp); join(outsider, group, profile(outsider));
        var first = saved(a, group); saved(outsider, group);
        var oldCursor = json(history(b, group, null, 1).andExpect(status().isOk())).path("nextCursor").asText();
        read(b, group, first).andExpect(status().isOk());
        mvc.perform(put("/api/v1/community/blocks/{id}", ap).with(user(b))).andExpect(status().isNoContent());
        var version = version(group); var before = json(conversation(b, group).andExpect(status().isOk()));
        var hidden = saved(a, group);
        var after = json(conversation(b, group).andExpect(status().isOk()));
        assertThat(after).isEqualTo(before); assertThat(version(group)).isEqualTo(version);
        read(b, group, hidden).andExpect(status().isNotFound());
        var history = json(history(b, group, null, 1).andExpect(status().isOk()));
        assertThat(history.path("items").size()).isOne(); assertThat(history.path("nextCursor").isNull()).isTrue();
        history(b, group, oldCursor, 1).andExpect(status().isNotFound());
        var memberList = json(members(b, group).andExpect(status().isOk())).path("items");
        assertThat(memberList.toString()).contains("UNAVAILABLE").doesNotContain(ap.toString());
        var read = json(read(b, group, UUID.fromString(history.path("items").get(0).path("messageId").asText())).andExpect(status().isOk()));
        assertThat(read.path("unreadCount").asInt()).isZero();
        var current = json(history(b, group, null, 1).andExpect(status().isOk()));
        mvc.perform(delete("/api/v1/community/blocks/{id}", ap).with(user(b))).andExpect(status().isNoContent());
        assertThat(json(history(b, group, null, 20).andExpect(status().isOk())).path("items").size()).isEqualTo(3);
        assertThat(json(conversation(b, group).andExpect(status().isOk())).path("unreadCount").asInt()).isOne();
        assertThat(jdbc.sql("select count(*) from community_chat_outbox where event_payload->'payload'->>'kind' = 'MESSAGE_RECEIVED' and event_payload->'payload'->>'targetId' = :id")
                .param("id", hidden.toString()).query(Long.class).single()).isOne();
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void departedAuthorsRemainInOtherMembersHistoryAcrossRemovalRejoinAndBlocking(boolean removed) throws Exception {
        var group = group(); join(b, group, bp); join(outsider, group, profile(outsider));
        var first = saved(b, group);
        clock.advance(Duration.ofSeconds(1)); var other = group(); saved(a, other);
        clock.advance(Duration.ofSeconds(1)); var second = saved(b, group);
        var before = json(read(a, group, first).andExpect(status().isOk()));
        assertThat(before.path("lastReadMessageId").asText()).isEqualTo(first.toString());
        assertThat(before.path("unreadCount").asInt()).isOne();
        var page = json(history(a, group, null, 1).andExpect(status().isOk()));
        var cursor = page.path("nextCursor").asText();
        var list = json(mvc.perform(get(ROOT + "/conversations").with(user(a)).param("limit", "1")).andExpect(status().isOk()));
        assertThat(list.path("items").get(0).path("conversationId").asText()).isEqualTo(group.toString());
        var listCursor = list.path("nextCursor").asText();
        remove(removed ? a : b, group, bp).andExpect(status().isNoContent());
        var retained = json(history(a, group, null, 20).andExpect(status().isOk())).path("items");
        assertThat(retained.findValuesAsText("messageId")).containsExactly(first.toString(), second.toString());
        assertThat(json(history(a, group, cursor, 1).andExpect(status().isOk())).path("items").get(0).path("messageId").asText()).isEqualTo(second.toString());
        assertThat(json(read(a, group, first).andExpect(status().isOk()))).isEqualTo(before);
        assertThat(json(conversation(outsider, group).andExpect(status().isOk())).path("unreadCount").asInt()).isEqualTo(2);
        assertThat(json(mvc.perform(get(ROOT + "/conversations").with(user(a)).param("limit", "1")).andExpect(status().isOk()))
                .path("items").get(0).path("conversationId").asText()).isEqualTo(group.toString());
        assertThat(json(mvc.perform(get(ROOT + "/conversations").with(user(a)).param("cursor", listCursor)).andExpect(status().isOk()))
                .path("items").get(0).path("conversationId").asText()).isEqualTo(other.toString());
        history(b, group, null, 20).andExpect(status().isNotFound()); read(b, group, first).andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/community/blocks/{id}", bp).with(user(a))).andExpect(status().isNoContent());
        assertThat(json(history(a, group, null, 1).andExpect(status().isOk())).path("items").size()).isZero();
        assertThat(json(conversation(a, group).andExpect(status().isOk())).path("unreadCount").asInt()).isZero();
        mvc.perform(delete("/api/v1/community/blocks/{id}", bp).with(user(a))).andExpect(status().isNoContent());
        assertThat(json(history(a, group, null, 20).andExpect(status().isOk())).path("items")).isEqualTo(retained);
        denied.add(b);
        assertThat(json(history(a, group, null, 20).andExpect(status().isOk())).path("items").size()).isZero();
        denied.clear();
        cursor = json(history(a, group, null, 1).andExpect(status().isOk())).path("nextCursor").asText();
        join(b, group, bp);
        assertThat(json(history(b, group, null, 20).andExpect(status().isOk())).path("items").size()).isZero();
        read(b, group, second).andExpect(status().isNotFound());
        assertThat(json(history(a, group, null, 20).andExpect(status().isOk())).path("items")).isEqualTo(retained);
        var fresh = saved(b, group);
        assertThat(json(history(a, group, cursor, 20).andExpect(status().isOk())).path("items").findValuesAsText("messageId")).containsExactly(second.toString());
        assertThat(json(history(b, group, null, 20).andExpect(status().isOk())).path("items").findValuesAsText("messageId")).containsExactly(fresh.toString());
        assertThat(json(read(a, group, second).andExpect(status().isOk())).path("unreadCount").asInt()).isOne();
        mvc.perform(put("/api/v1/community/blocks/{id}", bp).with(user(a))).andExpect(status().isNoContent());
        var hidden = json(history(a, group, null, 1).andExpect(status().isOk()));
        assertThat(hidden.path("items").size()).isZero(); assertThat(hidden.path("nextCursor").isNull()).isTrue();
        read(a, group, second).andExpect(status().isNotFound());
        assertThat(json(conversation(a, group).andExpect(status().isOk())).path("unreadCount").asInt()).isZero();
        mvc.perform(delete("/api/v1/community/blocks/{id}", bp).with(user(a))).andExpect(status().isNoContent());
        assertThat(json(history(a, group, null, 20).andExpect(status().isOk())).path("items").findValuesAsText("messageId"))
                .containsExactly(first.toString(), second.toString(), fresh.toString());
        denied.add(b);
        assertThat(json(history(a, group, null, 20).andExpect(status().isOk())).path("items").size()).isZero();
    }
    @Test
    void groupMessageAuthorEpochCannotBeMissingForgedOrReboundAfterDeparture() throws Exception {
        var group = group(); join(b, group, bp); var message = saved(b, group);
        var epoch = jdbc.sql("select sender_membership_id from community_chat_message where id = :id").param("id", message).query(UUID.class).single();
        var ownerEpoch = jdbc.sql("select id from community_chat_membership where conversation_id = :id and profile_id = :owner")
                .param("id", group).param("owner", ap).query(UUID.class).single();
        assertThatThrownBy(() -> jdbc.sql("update community_chat_message set sender_membership_id = :epoch where id = :id")
                .param("epoch", ownerEpoch).param("id", message).update()).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        for (var author : Arrays.asList(null, ownerEpoch)) {
            assertThatThrownBy(() -> insertGroupMessage(group, bp, author, 2)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        }
        remove(b, group, bp).andExpect(status().isNoContent()); join(b, group, bp);
        assertThatThrownBy(() -> insertGroupMessage(group, bp, epoch, 2)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        var fresh = saved(b, group);
        var newEpoch = jdbc.sql("select sender_membership_id from community_chat_message where id = :id").param("id", fresh).query(UUID.class).single();
        assertThat(newEpoch).isNotEqualTo(epoch);
        var other = group();
        assertThatThrownBy(() -> insertGroupMessage(other, bp, newEpoch, 1)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }
    @Test
    void retainedDepartedAuthorsUseBoundedFreshAccountBatchesBeyondTheCurrentRosterCap() throws Exception {
        var group = group();
        for (int index = 0; index < 101; index++) {
            var peer = profile(UUID.randomUUID()); fixtureMember(group, peer);
            var epoch = jdbc.sql("select id from community_chat_membership where conversation_id = :group and profile_id = :peer")
                    .param("group", group).param("peer", peer).query(UUID.class).single();
            insertGroupMessage(group, peer, epoch, index + 1);
            jdbc.sql("update community_chat_membership set departed_at = joined_at where id = :id").param("id", epoch).update();
        }
        jdbc.sql("update community_chat_conversation set last_sequence = 101 where id = :id").param("id", group).update();
        org.mockito.Mockito.clearInvocations(identity);
        assertThat(json(conversation(a, group).andExpect(status().isOk())).path("unreadCount").asInt()).isEqualTo(101);
        var requests = org.mockito.ArgumentCaptor.forClass(ChatIdentityHttpClient.Query.class);
        org.mockito.Mockito.verify(identity, org.mockito.Mockito.times(2)).authorize(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), requests.capture());
        assertThat(requests.getAllValues()).allSatisfy(request -> assertThat(request.accountIds()).hasSizeBetween(1, 100));
    }
    void insertGroupMessage(UUID group, UUID sender, UUID epoch, long sequence) {
        var id = UUID.randomUUID();
        jdbc.sql("insert into community_chat_message(id,conversation_id,sender_profile_id,sender_membership_id,client_message_id,server_sequence,content_ciphertext,content_fingerprint,created_at,expires_at) "
                + "values(:id,:group,:sender,:epoch,:client,:sequence,'synthetic-ciphertext','synthetic-fingerprint',:now,:expiry)")
                .param("id", id).param("group", group).param("sender", sender).param("epoch", epoch, java.sql.Types.OTHER)
                .param("client", UUID.randomUUID()).param("sequence", sequence).param("now", java.sql.Timestamp.from(clock.instant()))
                .param("expiry", java.sql.Timestamp.from(clock.instant().plus(Duration.ofDays(90)))).update();
    }
    @Test
    void hiddenMessagesDoNotReorderConversationListAndVisibilityCursorIsBoundToCurrentActor() throws Exception {
        var group = group(); join(b, group, bp); join(outsider, group, profile(outsider)); saved(outsider, group);
        clock.advance(Duration.ofSeconds(1)); var second = group(); join(b, second, bp); saved(a, second);
        mvc.perform(put("/api/v1/community/blocks/{id}", ap).with(user(b))).andExpect(status().isNoContent());
        var before = json(mvc.perform(get(ROOT + "/conversations").with(user(b))).andExpect(status().isOk()));
        clock.advance(Duration.ofSeconds(1)); saved(a, group);
        var after = json(mvc.perform(get(ROOT + "/conversations").with(user(b))).andExpect(status().isOk()));
        assertThat(after).isEqualTo(before);
        var page = json(mvc.perform(get(ROOT + "/conversations").with(user(b)).param("limit", "1")).andExpect(status().isOk()));
        var cursor = page.path("nextCursor").asText();
        mvc.perform(get(ROOT + "/conversations").with(user(a)).param("cursor", cursor)).andExpect(status().isNotFound());
    }
    @Test
    void archivePreservesCurrentEligibleHistoryAndReadStateButForbidsSendsAndRemovedReads() throws Exception {
        var group = group(); join(b, group, bp); var message = saved(a, group);
        mvc.perform(delete(ROOT + "/groups/{id}", group).with(user(a)).header("If-Match", quoted(version(group)))).andExpect(status().isNoContent());
        history(b, group, null, 20).andExpect(status().isOk()); read(b, group, message).andExpect(status().isOk());
        send(a, group, UUID.randomUUID(), UUID.randomUUID(), "Đã lưu trữ").andExpect(status().isConflict());
        remove(b, group, bp).andExpect(status().isNoContent()); history(b, group, null, 20).andExpect(status().isNotFound());
    }
    @Test
    void groupSenderRetractionUsesCurrentMembershipEpochAndPreservesOneTombstone() throws Exception {
        var group = group(); join(b, group, bp); join(outsider, group, profile(outsider));
        var message = saved(b, group);
        assertThat(json(conversation(a, group).andExpect(status().isOk())).path("unreadCount").asInt()).isOne();

        var retracted = json(retract(b, group, message).andExpect(status().isOk()));
        assertThat(retracted.path("state").asText()).isEqualTo("RETRACTED");
        assertThat(retracted.has("content")).isFalse();
        assertThat(json(history(a, group, null, 20).andExpect(status().isOk())).path("items").get(0)).isEqualTo(retracted);
        assertThat(json(conversation(a, group).andExpect(status().isOk())).path("unreadCount").asInt()).isZero();
        assertThat(json(conversation(outsider, group).andExpect(status().isOk())).path("unreadCount").asInt()).isZero();
        retract(a, group, message).andExpect(status().isNotFound());

        remove(b, group, bp).andExpect(status().isNoContent());
        retract(b, group, message).andExpect(status().isNotFound());
        join(b, group, bp);
        retract(b, group, message).andExpect(status().isNotFound());
        assertThat(jdbc.sql("select count(*) from community_chat_outbox where event_payload->'payload'->>'kind' = 'MESSAGE_RETRACTED'")
                .query(Long.class).single()).isOne();
    }
    @Test
    void currentSuspensionFiltersPeerTrafficAndDeniesActorIncludingSavedRetries() throws Exception {
        var group = group(); join(b, group, bp); var client = UUID.randomUUID(); var key = UUID.randomUUID();
        send(a, group, client, key, "Mẫu").andExpect(status().isCreated()); denied.add(a);
        assertThat(json(history(b, group, null, 20).andExpect(status().isOk())).path("items").size()).isZero();
        assertThat(json(conversation(b, group).andExpect(status().isOk())).path("unreadCount").asInt()).isZero();
        send(a, group, client, key, "Mẫu").andExpect(status().isNotFound());
    }
    @Test
    void failedGroupRecipientFactRollsBackMessageCommandSequenceAndUnread() throws Exception {
        var group = group(); join(b, group, bp); var key = UUID.randomUUID(); var client = UUID.randomUUID();
        jdbc.sql("alter table community_chat_outbox add constraint test_group_atomicity check (event_payload->'payload'->>'kind' <> 'MESSAGE_RECEIVED')").update();
        try {
            send(a, group, client, key, "Ghi thất bại tổng hợp").andExpect(status().isServiceUnavailable());
            assertThat(count("community_chat_message")).isZero();
            assertThat(jdbc.sql("select last_sequence from community_chat_conversation where id = :id").param("id", group).query(Long.class).single()).isZero();
            assertThat(jdbc.sql("select count(*) from community_chat_command where operation = 'SEND_MESSAGE'").query(Long.class).single()).isZero();
        } finally { jdbc.sql("alter table community_chat_outbox drop constraint test_group_atomicity").update(); }
        send(a, group, client, key, "Ghi thất bại tổng hợp").andExpect(status().isCreated());
        assertThat(json(conversation(b, group).andExpect(status().isOk())).path("unreadCount").asInt()).isOne();
    }
    @Test
    void groupReadMaxIsMonotonicAcrossReorderedDevicesAndRejectsForeignCursorAndMessage() throws Exception {
        var group = group(); join(b, group, bp); var first = saved(a, group); var second = saved(a, group);
        var cursor = json(history(b, group, null, 1).andExpect(status().isOk())).path("nextCursor").asText();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var tasks = List.<Callable<Integer>>of(() -> read(b, group, first).andReturn().getResponse().getStatus(),
                    () -> read(b, group, second).andReturn().getResponse().getStatus());
            for (var result : executor.invokeAll(tasks)) assertThat(result.get()).isEqualTo(200);
        }
        var result = json(read(b, group, first).andExpect(status().isOk()));
        assertThat(result.path("lastReadMessageId").asText()).isEqualTo(second.toString()); assertThat(result.path("unreadCount").asInt()).isZero();
        history(a, group, cursor, 1).andExpect(status().isNotFound());
        var other = group(); join(b, other, bp); var foreign = saved(a, other);
        read(b, group, foreign).andExpect(status().isNotFound()); history(b, other, cursor, 1).andExpect(status().isNotFound());
    }
    @Test
    void committedRemovalWinsOverSendThatAlreadyCompletedItsIdentityLookup() throws Exception {
        var group = group(); join(b, group, bp);
        var auth = groupAccess.authorize(a, group, bp, UUID.randomUUID()); var expected = version(group);
        var locked = new CountDownLatch(1); var release = new CountDownLatch(1); var accountChecked = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            var query = call.getArgument(2, ChatIdentityHttpClient.Query.class); accountChecked.countDown();
            return new ChatIdentityHttpClient.Result(query.accountIds());
        }).when(identity).authorize(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
        try (var executor = Executors.newFixedThreadPool(2)) {
            var removal = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
                groupTransactions.remove(group, auth, bp, expected, UUID.randomUUID()); locked.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Removal fixture timeout"); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); throw new AssertionError(exception); }
                return true;
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            var sending = executor.submit(() -> send(b, group, UUID.randomUUID(), UUID.randomUUID(), "Không ghi sau remove").andReturn().getResponse().getStatus());
            try { assertThat(accountChecked.await(10, TimeUnit.SECONDS)).isTrue(); }
            finally { release.countDown(); }
            assertThat(removal.get(10, TimeUnit.SECONDS)).isTrue(); assertThat(sending.get(10, TimeUnit.SECONDS)).isEqualTo(404);
        } finally { release.countDown(); }
        assertThat(count("community_chat_message")).isZero();
    }
    UUID saved(UUID actor, UUID group) throws Exception { return UUID.fromString(json(send(actor, group, UUID.randomUUID(), UUID.randomUUID(), "Tin nhắn mẫu").andExpect(status().isCreated())).path("message").path("messageId").asText()); }
    ResultActions send(UUID actor, UUID group, UUID client, UUID key, String content) throws Exception {
        return mvc.perform(post(ROOT + "/conversations/{id}/messages", group).with(user(actor)).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("clientMessageId", client, "content", content))));
    }
    ResultActions history(UUID actor, UUID group, String cursor, int limit) throws Exception {
        var request = get(ROOT + "/conversations/{id}/messages", group).with(user(actor)).param("limit", Integer.toString(limit));
        if (cursor != null) request.param("cursor", cursor); return mvc.perform(request);
    }
    ResultActions retract(UUID actor, UUID group, UUID message) throws Exception {
        return mvc.perform(delete(ROOT + "/conversations/{conversation}/messages/{message}", group, message).with(user(actor)));
    }
    ResultActions clear(UUID actor, UUID group, UUID key) throws Exception {
        return mvc.perform(delete(ROOT + "/conversations/{id}", group).with(user(actor))
                .header("Idempotency-Key", key));
    }
    ResultActions read(UUID actor, UUID group, UUID message) throws Exception {
        return mvc.perform(put(ROOT + "/conversations/{id}/read-cursor", group).with(user(actor)).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("lastReadMessageId", message))));
    }
    ResultActions conversation(UUID actor, UUID group) throws Exception { return mvc.perform(get(ROOT + "/conversations/{id}", group).with(user(actor))); }
}
