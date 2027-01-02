package com.mentalbridge.community.feed;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.mentalbridge.community.feed.CommunityInteractionService.Reactor;
import com.mentalbridge.community.feed.CommunityPostReactionEntity.Reaction;

@Repository
class CommunityPostReactorRepository {

	private final JdbcClient jdbc;

	CommunityPostReactorRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	List<Reactor> findVisibleReactors(UUID postId, UUID viewer) {
		return jdbc.sql("""
				SELECT r.profile_id, p.display_name, p.avatar_preset, r.reaction, r.updated_at
				FROM community_post_reaction r
				JOIN community_profile p ON p.id = r.profile_id
				WHERE r.post_id = :postId AND p.status = 'ACTIVE'
				  AND NOT EXISTS (
				      SELECT 1 FROM community_block b
				      WHERE (b.blocker_profile_id = :viewer AND b.blocked_profile_id = r.profile_id)
				         OR (b.blocker_profile_id = r.profile_id AND b.blocked_profile_id = :viewer))
				ORDER BY r.updated_at DESC
				LIMIT 100
				""").param("postId", postId).param("viewer", viewer)
				.query((rs, row) -> new Reactor(rs.getObject("profile_id", UUID.class), rs.getString("display_name"),
						rs.getString("avatar_preset") == null ? null : AvatarPreset.valueOf(rs.getString("avatar_preset")),
						Reaction.valueOf(rs.getString("reaction")), rs.getTimestamp("updated_at").toInstant(),
						rs.getObject("profile_id", UUID.class).equals(viewer)))
				.list();
	}
}
