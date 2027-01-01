package com.mentalbridge.community.feed;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.community.feed.CommunityPostRequests.WritePostRequest;
import com.mentalbridge.community.feed.CommunityResponses.Media;
import com.mentalbridge.community.feed.CommunityResponses.PostDetail;
import com.mentalbridge.community.shared.CommunityApiException;

@Service
public class CommunityPostService {

	private final CommunityProfileRepository profiles;
	private final CommunityPostRepository posts;
	private final CommunityMediaRepository media;
	private final CommunityFeedService feed;
	private final CommunityTopicService topicService;
	private final CommunityCommentRepository comments;
	private final CommunityCommentRevisionRepository revisions;

	public CommunityPostService(CommunityProfileRepository profiles, CommunityPostRepository posts,
			CommunityMediaRepository media, CommunityFeedService feed, CommunityTopicService topicService,
			CommunityCommentRepository comments, CommunityCommentRevisionRepository revisions) {
		this.profiles = profiles;
		this.posts = posts;
		this.media = media;
		this.feed = feed;
		this.topicService = topicService;
		this.comments = comments;
		this.revisions = revisions;
	}

	@Transactional
	public VersionedPost create(UUID subject, String idempotencyKey, WritePostRequest request) {
		var key = validateIdempotencyKey(idempotencyKey);
		var kind = request.kind() == null ? CommunityPostEntity.Kind.POST : request.kind();
		var input = validate(request, CommunityPostEntity.AuthorMode.PROFILE, kind);
		var fingerprint = fingerprint(input, true);
		var legacyFingerprint = request.authorMode() == null ? fingerprint(input, false) : null;
		var now = Instant.now();
		profiles.createIfAbsent(UUID.randomUUID(), subject, CommunityProfileService.DEFAULT_DISPLAY_NAME, now);
		var owner = profiles.findByAccountSubjectForUpdate(subject)
				.filter(profile -> profile.status() == CommunityProfileEntity.Status.ACTIVE)
				.orElseThrow(CommunityApiException::communityAccessUnavailable);

		var replay = posts.findByOwnerAndIdempotencyKeyForUpdate(owner.id(), key);
		if (replay.isPresent()) {
			var storedFingerprint = replay.get().requestFingerprint();
			if (!fingerprint.equals(storedFingerprint)
					&& (legacyFingerprint == null || !legacyFingerprint.equals(storedFingerprint))) {
				throw CommunityApiException.idempotencyKeyReused();
			}
			return versioned(replay.get());
		}
		topicService.validatePostTopics(input.topics(), Set.of());

		var post = new CommunityPostEntity(UUID.randomUUID(), owner, input.kind(), input.content(), input.topics(), key,
				fingerprint, input.authorMode(), input.resourceId(), input.sensitiveContentWarning(), now);
		post = posts.saveAndFlush(post);
		replaceMedia(post, owner, input.mediaIds(), now);
		posts.flush();
		return versioned(post);
	}

	@Transactional
	public VersionedPost update(UUID subject, UUID postId, long expectedVersion, WritePostRequest request) {
		var post = owned(postId, subject);
		if (request.kind() != null && request.kind() != post.kind()) {
			throw CommunityApiException.invalidPostInput();
		}
		var input = validate(request, post.authorMode(), post.kind());
		topicService.validatePostTopics(input.topics(), post.topics());
		verifyVersion(post, expectedVersion);
		var now = Instant.now();
		post.update(input.content(), input.topics(), input.authorMode(), input.resourceId(),
				input.sensitiveContentWarning(), now);
		replaceMedia(post, post.author(), input.mediaIds(), now);
		posts.flush();
		return versioned(post);
	}

	@Transactional
	public void delete(UUID subject, UUID postId, long expectedVersion) {
		var post = owned(postId, subject);
		verifyVersion(post, expectedVersion);
		var now = Instant.now();
		for (var item : new ArrayList<>(post.media())) {
			item.detach(now);
			post.removeMedia(item);
		}
		post.delete(now);
		posts.flush();
	}

	@Transactional(readOnly = true)
	public List<Media> readyMedia(UUID postId) {
		return media.findByPostAndState(postId, CommunityMediaEntity.State.READY).stream().map(Media::from).toList();
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void moderatePostState(UUID postId, String nextState, Instant now) {
		posts.updateModeratedState(postId, nextState, now);
	}

	// comment_count counts ACTIVE comments, so it moves with every moderated comment state change.
	@Transactional(propagation = Propagation.MANDATORY)
	public void moderateCommentState(UUID commentId, UUID actorSubject, String priorState, String nextState,
			String contentSnapshot, long nextVersion, Instant now) {
		comments.updateModeratedState(commentId, nextState, now);
		if (priorState.equals("ACTIVE") && !nextState.equals("ACTIVE")) {
			posts.decrementCommentCountOfComment(commentId, now);
		}
		else if (!priorState.equals("ACTIVE") && nextState.equals("ACTIVE")) {
			posts.incrementCommentCountOfComment(commentId, now);
		}
		revisions.insertModerated(UUID.randomUUID(), commentId, actorSubject, contentSnapshot, nextState, nextVersion,
				now);
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public void changeSensitiveContentWarning(UUID postId, String warning, Instant now) {
		posts.updateSensitiveContentWarning(postId, warning, now);
	}

	private CommunityPostEntity owned(UUID postId, UUID subject) {
		return posts.findOwnedActiveByIdForUpdate(postId, subject, CommunityPostEntity.State.ACTIVE)
				.orElseThrow(CommunityApiException::postNotFound);
	}

	private void verifyVersion(CommunityPostEntity post, long expectedVersion) {
		if (post.version() != expectedVersion) {
			throw CommunityApiException.versionMismatch();
		}
	}

	private void replaceMedia(CommunityPostEntity post, CommunityProfileEntity owner, List<UUID> requestedIds,
			Instant now) {
		var lockOrder = requestedIds.stream().sorted().toList();
		var requested = lockOrder.isEmpty() ? List.<CommunityMediaEntity>of()
				: media.findAllByIdForUpdate(lockOrder);
		if (requested.size() != requestedIds.size()) {
			throw CommunityApiException.mediaNotAttachable();
		}
		var byId = requested.stream().collect(java.util.stream.Collectors.toMap(CommunityMediaEntity::id, item -> item));
		var preservedNonReady = post.media().stream()
				.filter(existing -> existing.state() != CommunityMediaEntity.State.READY
						&& !byId.containsKey(existing.id()))
				.count();
		if (requestedIds.size() + preservedNonReady > 10) {
			throw CommunityApiException.mediaNotAttachable();
		}
		for (var item : requested) {
			if (profiles.existsByAvatarMediaId(item.id())) {
				throw CommunityApiException.mediaNotAttachable();
			}
			var alreadyAttachedToPost = item.post() != null && item.post().id().equals(post.id());
			if (!item.owner().id().equals(owner.id())
					|| (!alreadyAttachedToPost && (item.state() != CommunityMediaEntity.State.READY || item.post() != null))) {
				throw CommunityApiException.mediaNotAttachable();
			}
			if (post.kind() == CommunityPostEntity.Kind.REEL && item.mediaType() != CommunityMediaEntity.Type.VIDEO) {
				throw CommunityApiException.invalidPostInput();
			}
		}
		for (var existing : new ArrayList<>(post.media())) {
			// Non-READY attachments are deliberately absent from the read projection. Their
			// omission from mediaIds therefore cannot mean that the owner asked to detach
			// them. Only an omitted READY attachment is an explicit removal.
			if (!byId.containsKey(existing.id()) && existing.state() == CommunityMediaEntity.State.READY) {
				existing.detach(now);
				post.removeMedia(existing);
			}
		}
		for (short position = 0; position < requestedIds.size(); position++) {
			var item = byId.get(requestedIds.get(position));
			item.attachTo(post, position, now);
			post.addMedia(item);
		}
	}

	private ValidatedPost validate(WritePostRequest request, CommunityPostEntity.AuthorMode fallbackAuthorMode,
			CommunityPostEntity.Kind kind) {
		var content = Normalizer.normalize(request.content(), Normalizer.Form.NFC).trim();
		if (content.codePointCount(0, content.length()) > 5000 || hasUnpairedSurrogate(content)) {
			throw CommunityApiException.invalidPostInput();
		}
		var topics = new LinkedHashSet<>(request.topics());
		if (topics.size() != request.topics().size() || topics.size() > 3 || topics.contains(null)) {
			throw CommunityApiException.invalidPostInput();
		}
		var suppliedMediaIds = request.mediaIds();
		if (suppliedMediaIds.size() > 10 || suppliedMediaIds.stream().anyMatch(java.util.Objects::isNull)
				|| new LinkedHashSet<>(suppliedMediaIds).size() != suppliedMediaIds.size()) {
			throw CommunityApiException.invalidPostInput();
		}
		var reelShapeInvalid = kind == CommunityPostEntity.Kind.REEL
				&& (!topics.isEmpty() || suppliedMediaIds.size() != 1);
		var postEmpty = kind == CommunityPostEntity.Kind.POST && content.isEmpty() && suppliedMediaIds.isEmpty();
		if (reelShapeInvalid || postEmpty) {
			throw CommunityApiException.invalidPostInput();
		}
		var mediaIds = List.copyOf(suppliedMediaIds);
		var authorMode = request.authorMode() == null ? fallbackAuthorMode : request.authorMode();
		return new ValidatedPost(kind, content, topics, mediaIds, authorMode, request.resourceId(),
				request.sensitiveContentWarning());
	}

	private boolean hasUnpairedSurrogate(String value) {
		for (var index = 0; index < value.length(); index++) {
			var current = value.charAt(index);
			if (Character.isHighSurrogate(current)) {
				if (++index >= value.length() || !Character.isLowSurrogate(value.charAt(index))) {
					return true;
				}
			}
			else if (Character.isLowSurrogate(current)) {
				return true;
			}
		}
		return false;
	}

	private String validateIdempotencyKey(String value) {
		if (value == null || value.length() < 16 || value.length() > 128
				|| value.chars().anyMatch(character -> character < 33 || character > 126)) {
			throw CommunityApiException.invalidIdempotencyKey();
		}
		return value;
	}

	private String fingerprint(ValidatedPost input, boolean includeAuthorMode) {
		try {
			var digest = MessageDigest.getInstance("SHA-256");
			if (input.kind() == CommunityPostEntity.Kind.REEL) {
				add(digest, input.kind().name());
			}
			add(digest, input.content());
			input.topics().stream().sorted(Comparator.comparingInt(Enum::ordinal))
					.forEach(topic -> add(digest, topic.name()));
			input.mediaIds().forEach(id -> add(digest, id.toString()));
			if (input.resourceId() != null) {
				add(digest, input.resourceId().toString());
			}
			if (input.sensitiveContentWarning() != null) {
				add(digest, input.sensitiveContentWarning().name());
			}
			if (includeAuthorMode) {
				add(digest, input.authorMode().name());
			}
			return HexFormat.of().formatHex(digest.digest());
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}

	private void add(MessageDigest digest, String value) {
		var bytes = value.getBytes(StandardCharsets.UTF_8);
		digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
		digest.update(bytes);
	}

	private VersionedPost versioned(CommunityPostEntity post) {
		return new VersionedPost(feed.toDetail(post, post.author().id()), post.version());
	}

	private record ValidatedPost(CommunityPostEntity.Kind kind, String content, Set<CommunityTopic> topics, List<UUID> mediaIds,
			CommunityPostEntity.AuthorMode authorMode, UUID resourceId,
			CommunitySensitiveContentWarning sensitiveContentWarning) {
	}

	public record VersionedPost(PostDetail body, long version) {
	}
}
