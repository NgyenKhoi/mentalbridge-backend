package com.mentalbridge.community.chat;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

// Circles keep JdbcTemplate: the queries rely on database now(), row-value cursors and a composite member key.
@Repository
class CommunityCircleRepository {
    private final JdbcTemplate db;

    CommunityCircleRepository(JdbcTemplate db) { this.db = db; }

    List<UUID> visibleIds(UUID profile, UUID cursor, int fetch) {
        return db.query("select c.id from community_circle c join community_circle_member m on m.circle_id=c.id where m.profile_id=? and m.state in ('ACTIVE','PENDING') and c.state='ACTIVE' and (?::uuid is null or c.id > ?::uuid) order by c.id limit ?",
                (rs, n) -> rs.getObject(1, UUID.class), profile, cursor, cursor, fetch);
    }

    List<Map<String,Object>> createReplay(UUID owner, UUID key) {
        return db.queryForList("select id, request_fingerprint from community_circle where owner_profile_id=? and idempotency_key=?", owner, key);
    }

    long createdInLastDay(UUID owner) {
        return db.queryForObject("select count(*) from community_circle where owner_profile_id=? and created_at > now()-interval '1 day'", Long.class, owner);
    }

    void insertCircle(UUID id, UUID owner, String nameCiphertext, String descriptionCiphertext, UUID key, String fingerprint) {
        db.update("insert into community_circle(id,owner_profile_id,name_ciphertext,description_ciphertext,state,idempotency_key,request_fingerprint) values(?,?,?,?,'ACTIVE',?,?)",
                id, owner, nameCiphertext, descriptionCiphertext, key, fingerprint);
    }

    void insertOwner(UUID id, UUID owner) {
        db.update("insert into community_circle_member(circle_id,profile_id,inviter_profile_id,role,state,joined_at) values(?,?,?,'OWNER','ACTIVE',now())", id, owner, owner);
    }

    void insertInvite(UUID id, UUID inviter, UUID target) {
        db.update("insert into community_circle_member(circle_id,profile_id,inviter_profile_id,role,state) values(?,?,?,'MEMBER','PENDING')", id, target, inviter);
    }

    List<MemberRow> activeMembers(UUID id) {
        return db.query("select profile_id,role,joined_at from community_circle_member where circle_id=? and state='ACTIVE' order by role desc,joined_at,profile_id",
                (rs, n) -> new MemberRow(rs.getObject("profile_id", UUID.class), rsString(rs, "role"), rsInstant(rs, "joined_at")), id);
    }

    List<Map<String,Object>> memberState(UUID id, UUID profile) {
        return db.queryForList("select state from community_circle_member where circle_id=? and profile_id=?", id, profile);
    }

    long activeOrPendingMembers(UUID id) {
        return db.queryForObject("select count(*) from community_circle_member where circle_id=? and state in ('ACTIVE','PENDING')", Long.class, id);
    }

    List<Map<String,Object>> invitation(UUID id, UUID profile) {
        return db.queryForList("select state,inviter_profile_id from community_circle_member where circle_id=? and profile_id=?", id, profile);
    }

    void decideInvitation(UUID id, UUID profile, String state) {
        db.update("update community_circle_member set state=?,joined_at=" + (state.equals("ACTIVE") ? "now()" : "null") + " where circle_id=? and profile_id=?", state, id, profile);
    }

    void removeMember(UUID id, UUID target) {
        db.update("update community_circle_member set state='REMOVED', joined_at=null where circle_id=? and profile_id=?", id, target);
    }

    void archive(UUID id) {
        db.update("update community_circle set state='ARCHIVED' where id=?", id);
    }

    boolean entryCursorExists(UUID cursor, UUID id, UUID parent) {
        return db.queryForObject("select count(*) from community_circle_entry where id=? and circle_id=? and parent_id is not distinct from ?::uuid", Long.class, cursor, id, parent) != 0;
    }

    List<Map<String,Object>> activeEntries(UUID id, UUID parent, UUID cursor, int fetch) {
        return db.queryForList("select * from community_circle_entry e where circle_id=? and parent_id is not distinct from ?::uuid and state='ACTIVE' and (?::uuid is null or (created_at,id) < (select created_at,id from community_circle_entry where id=?::uuid)) order by created_at desc,id desc limit ?", id, parent, cursor, cursor, fetch);
    }

    List<Map<String,Object>> entryReplay(UUID author, UUID key) {
        return db.queryForList("select * from community_circle_entry where author_profile_id=? and idempotency_key=?", author, key);
    }

    long entriesInLastMinute(UUID author) {
        return db.queryForObject("select count(*) from community_circle_entry where author_profile_id=? and created_at > now()-interval '1 minute'", Long.class, author);
    }

    void insertEntry(UUID entryId, UUID id, UUID parent, UUID author, String contentCiphertext, UUID key, String fingerprint) {
        db.update("insert into community_circle_entry(id,circle_id,parent_id,author_profile_id,content_ciphertext,state,idempotency_key,request_fingerprint) values(?,?,?,?,?,'ACTIVE',?,?)", entryId, id, parent, author, contentCiphertext, key, fingerprint);
    }

    Map<String,Object> entry(UUID entryId) {
        return db.queryForMap("select * from community_circle_entry where id=?", entryId);
    }

    List<Map<String,Object>> entryAuthor(UUID id, UUID entryId) {
        return db.queryForList("select author_profile_id from community_circle_entry where circle_id=? and id=?", id, entryId);
    }

    void deleteEntry(UUID id, UUID entryId) {
        db.update("update community_circle_entry set state='DELETED',content_ciphertext='' where circle_id=? and id=?", id, entryId);
    }

    List<Map<String,Object>> lockActive(UUID id) {
        return db.queryForList("select * from community_circle where id=? and state='ACTIVE' for update", id);
    }

    List<Map<String,Object>> owner(UUID id) {
        return db.queryForList("select owner_profile_id from community_circle where id=?", id);
    }

    List<Map<String,Object>> activeRole(UUID id, UUID profile) {
        return db.queryForList("select role from community_circle_member where circle_id=? and profile_id=? and state='ACTIVE'", id, profile);
    }

    Map<String,Object> circleView(UUID id, UUID profile) {
        return db.queryForMap("select c.*,m.state membership,m.role,(select count(*) from community_circle_member n where n.circle_id=c.id and n.state='ACTIVE') member_count from community_circle c join community_circle_member m on m.circle_id=c.id where c.id=? and m.profile_id=?", id, profile);
    }

    Boolean isOwner(UUID profile, UUID id) {
        return db.queryForObject("select owner_profile_id=? from community_circle where id=?", Boolean.class, profile, id);
    }

    List<Map<String,Object>> activeRootAuthor(UUID id, UUID parent) {
        return db.queryForList("select author_profile_id from community_circle_entry where circle_id=? and id=? and parent_id is null and state='ACTIVE'", id, parent);
    }

    private static String rsString(ResultSet rs, String key) { try { return rs.getString(key); } catch (SQLException e) { throw ChatException.unavailable(); } }
    private static Instant rsInstant(ResultSet rs, String key) { try { return rs.getTimestamp(key).toInstant(); } catch (SQLException e) { throw ChatException.unavailable(); } }

    record MemberRow(UUID profileId, String role, Instant joinedAt) {}
}
