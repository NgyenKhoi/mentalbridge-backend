package com.mentalbridge.community.chat;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface ChatConversationRepository extends JpaRepository<ChatConversationEntity, UUID> {
    @Query("""
            select c from ChatConversationEntity c where c.firstProfileId = :viewer or c.secondProfileId = :viewer
            or exists (select m.id from ChatMembershipEntity m where m.conversationId = c.id and m.profileId = :viewer and m.departedAt is null)
            """)
    List<ChatConversationEntity> visibleTo(@Param("viewer") UUID viewer);
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from ChatConversationEntity c where c.id = :id")
    Optional<ChatConversationEntity> lock(@Param("id") UUID id);
    Optional<ChatConversationEntity> findByFirstProfileIdAndSecondProfileId(UUID first, UUID second);
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select conversation from ChatConversationEntity conversation
            where conversation.firstProfileId = :viewer or conversation.secondProfileId = :viewer
            or exists (select m.id from ChatMembershipEntity m where m.conversationId = conversation.id and m.profileId = :viewer and m.departedAt is null)
            order by conversation.id
            """)
    List<ChatConversationEntity> relationships(@Param("viewer") UUID viewer);
}
