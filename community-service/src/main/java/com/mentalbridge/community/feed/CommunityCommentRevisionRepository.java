package com.mentalbridge.community.feed;

import java.time.Instant;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface CommunityCommentRevisionRepository extends JpaRepository<CommunityCommentRevisionEntity, UUID> {

	@Modifying
	@Query(value = """
			insert into community_comment_revision
			(id, comment_id, changed_by_profile_id, changed_by_subject, change_type, content_snapshot, state_snapshot, comment_version, changed_at)
			values (:id, :comment, null, :actor, 'MODERATED', :content, :state, :version, :now)
			""", nativeQuery = true)
	int insertModerated(@Param("id") UUID id, @Param("comment") UUID commentId, @Param("actor") UUID actorSubject,
			@Param("content") String content, @Param("state") String state, @Param("version") long version,
			@Param("now") Instant now);
}
