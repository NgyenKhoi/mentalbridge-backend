package com.mentalbridge.community.feed;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

interface CommunityPostRepository extends JpaRepository<CommunityPostEntity, UUID> {

	@Query(value = """
			SELECT post.*
			FROM community_post post
			WHERE post.state = 'ACTIVE'
			  AND post.kind = :kind
			  AND (CAST(:authorProfileId AS uuid) IS NULL OR (post.author_profile_id = :authorProfileId AND post.author_mode = 'PROFILE'))
			  AND (:filterByTopics = false OR EXISTS (
			      SELECT 1 FROM community_post_topic topic
			      WHERE topic.post_id = post.id AND topic.topic_code IN (:topicCodes)
			  ))
			  AND (:viewerProfileId IS NULL OR NOT EXISTS (
			      SELECT 1 FROM community_block block
			      WHERE (block.blocker_profile_id = :viewerProfileId AND block.blocked_profile_id = post.author_profile_id)
			         OR (block.blocker_profile_id = post.author_profile_id AND block.blocked_profile_id = :viewerProfileId)
			  ))
			  AND (:viewerProfileId IS NULL OR NOT EXISTS (
			      SELECT 1 FROM community_content_hide hidden
			      WHERE hidden.hider_profile_id = :viewerProfileId
			        AND hidden.target_type = 'POST' AND hidden.target_id = post.id
			  ))
			  AND (CAST(:cursorPublishedAt AS timestamptz) IS NULL
			       OR post.published_at < :cursorPublishedAt
			       OR (post.published_at = :cursorPublishedAt AND post.id < :cursorPostId))
			ORDER BY post.published_at DESC, post.id DESC
			""", nativeQuery = true)
	List<CommunityPostEntity> findFeed(@Param("kind") String kind, @Param("filterByTopics") boolean filterByTopics,
			@Param("topicCodes") List<String> topicCodes,
			@Param("viewerProfileId") UUID viewerProfileId,
			@Param("authorProfileId") UUID authorProfileId,
			@Param("cursorPublishedAt") Instant cursorPublishedAt,
			@Param("cursorPostId") UUID cursorPostId,
			Pageable pageable);

	@Query(value = """
			SELECT post.*
			FROM community_post post
			WHERE post.id IN (:postIds)
			  AND post.state = 'ACTIVE'
			  AND NOT EXISTS (
			      SELECT 1 FROM community_block block
			      WHERE (block.blocker_profile_id = :viewerProfileId AND block.blocked_profile_id = post.author_profile_id)
			         OR (block.blocker_profile_id = post.author_profile_id AND block.blocked_profile_id = :viewerProfileId)
			  )
			  AND NOT EXISTS (
			      SELECT 1 FROM community_content_hide hidden
			      WHERE hidden.hider_profile_id = :viewerProfileId
			        AND hidden.target_type = 'POST' AND hidden.target_id = post.id
			  )
			""", nativeQuery = true)
	List<CommunityPostEntity> findVisibleByIds(@Param("postIds") List<UUID> postIds,
			@Param("viewerProfileId") UUID viewerProfileId);

	@Query(value = """
			SELECT post.*
			FROM community_post post
			WHERE post.id = :postId
			  AND post.state = 'ACTIVE'
			  AND (:viewerProfileId IS NULL OR NOT EXISTS (
			      SELECT 1 FROM community_block block
			      WHERE (block.blocker_profile_id = :viewerProfileId AND block.blocked_profile_id = post.author_profile_id)
			         OR (block.blocker_profile_id = post.author_profile_id AND block.blocked_profile_id = :viewerProfileId)
			  ))
			  AND (:viewerProfileId IS NULL OR NOT EXISTS (
			      SELECT 1 FROM community_content_hide hidden
			      WHERE hidden.hider_profile_id = :viewerProfileId
			        AND hidden.target_type = 'POST' AND hidden.target_id = post.id
			  ))
			""", nativeQuery = true)
	Optional<CommunityPostEntity> findVisibleById(@Param("postId") UUID postId,
			@Param("viewerProfileId") UUID viewerProfileId);

	@Query(value = """
			SELECT post.*
			FROM community_post post
			WHERE post.id = :postId
			  AND post.state = 'ACTIVE'
			  AND NOT EXISTS (
			      SELECT 1 FROM community_block block
			      WHERE (block.blocker_profile_id = :viewerProfileId AND block.blocked_profile_id = post.author_profile_id)
			         OR (block.blocker_profile_id = post.author_profile_id AND block.blocked_profile_id = :viewerProfileId)
			  )
			  AND NOT EXISTS (
			      SELECT 1 FROM community_content_hide hidden
			      WHERE hidden.hider_profile_id = :viewerProfileId
			        AND hidden.target_type = 'POST' AND hidden.target_id = post.id
			  )
			FOR UPDATE
			""", nativeQuery = true)
	Optional<CommunityPostEntity> findVisibleByIdForUpdate(@Param("postId") UUID postId,
			@Param("viewerProfileId") UUID viewerProfileId);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query(value = "select post.* from community_post post where post.id = :postId and post.state = 'ACTIVE' for update",
			nativeQuery = true)
	Optional<CommunityPostEntity> findActiveByIdForUpdate(@Param("postId") UUID postId);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("""
			select post from CommunityPostEntity post
			where post.author.id = :ownerId and post.idempotencyKey = :idempotencyKey
			""")
	Optional<CommunityPostEntity> findByOwnerAndIdempotencyKeyForUpdate(@Param("ownerId") UUID ownerId,
			@Param("idempotencyKey") String idempotencyKey);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("""
			select post from CommunityPostEntity post
			where post.id = :postId and post.author.accountSubject = :subject and post.state = :state
			""")
	Optional<CommunityPostEntity> findOwnedActiveByIdForUpdate(@Param("postId") UUID postId,
			@Param("subject") UUID subject, @Param("state") CommunityPostEntity.State state);

	@Modifying
	@Query(value = """
			update community_post set comment_count = greatest(comment_count - 1, 0), updated_at = :now, version = version + 1
			where id = (select post_id from community_comment where id = :commentId)
			""", nativeQuery = true)
	int decrementCommentCountOfComment(@Param("commentId") UUID commentId, @Param("now") Instant now);

	@Modifying
	@Query(value = """
			update community_post set comment_count = comment_count + 1, updated_at = :now, version = version + 1
			where id = (select post_id from community_comment where id = :commentId)
			""", nativeQuery = true)
	int incrementCommentCountOfComment(@Param("commentId") UUID commentId, @Param("now") Instant now);

	@Modifying
	@Query(value = "update community_post set state = :state, updated_at = :now, version = version + 1 where id = :id",
			nativeQuery = true)
	int updateModeratedState(@Param("id") UUID id, @Param("state") String state, @Param("now") Instant now);

	@Modifying
	@Query(value = """
			update community_post
			set sensitive_content_warning = cast(:warning as varchar), updated_at = :now, version = version + 1
			where id = :id
			""", nativeQuery = true)
	int updateSensitiveContentWarning(@Param("id") UUID id, @Param("warning") String warning,
			@Param("now") Instant now);
}
