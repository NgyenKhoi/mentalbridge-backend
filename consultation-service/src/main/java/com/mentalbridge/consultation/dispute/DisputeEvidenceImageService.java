package com.mentalbridge.consultation.dispute;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.mentalbridge.consultation.dispute.AppointmentDisputeResponse.EvidenceImage;
import com.mentalbridge.consultation.shared.ApiException;
import com.mentalbridge.consultation.specialist.SpecialistCredentialStorage;

@Service
public class DisputeEvidenceImageService {

	static final int MAX_IMAGES = 3;
	static final long MAX_BYTES = 5L * 1024 * 1024;
	private static final Duration VIEW_TTL = Duration.ofMinutes(5);

	private final JdbcClient jdbc;
	private final ObjectProvider<SpecialistCredentialStorage> storage;
	private final TransactionTemplate transactions;
	private final Clock clock;

	public DisputeEvidenceImageService(JdbcClient jdbc, ObjectProvider<SpecialistCredentialStorage> storage,
			TransactionTemplate transactions, Clock clock) {
		this.jdbc = jdbc;
		this.storage = storage;
		this.transactions = transactions;
		this.clock = clock;
	}

	public EvidenceImage upload(UUID userId, UUID appointmentId, String idempotencyKey, MultipartFile file) {
		var contents = read(file);
		var mediaType = detectType(contents);
		if (mediaType == null) throw invalidImage();
		var digest = sha256(contents);
		var replay = findCommand(userId, idempotencyKey);
		if (replay != null) return replayed(replay, appointmentId, digest);
		var target = accepting(target(userId, appointmentId, false));
		var fileStorage = storage.getIfAvailable();
		if (fileStorage == null) throw storageUnavailable();
		var id = UUID.randomUUID();
		SpecialistCredentialStorage.StoredFile stored;
		try {
			stored = fileStorage.upload(contents, "appointment-disputes/" + target.disputeId() + "/" + id, mediaType);
		}
		catch (SpecialistCredentialStorage.StorageFailure exception) {
			throw storageUnavailable();
		}
		StoredImage outcome;
		try {
			outcome = transactions.execute(status -> {
				var locked = target(userId, appointmentId, true);
				var existing = findCommand(userId, idempotencyKey);
				if (existing != null) return existing;
				accepting(locked);
				jdbc.sql("""
						insert into appointment_dispute_evidence_image (
						 id, dispute_id, uploaded_by_account_id, media_type, file_bytes, content_sha256,
						 storage_key, storage_format, idempotency_key, created_at
						) values (:id, :disputeId, :userId, :mediaType, :bytes, :digest, :key, :format, :command, :now)
						""").param("id", id).param("disputeId", target.disputeId()).param("userId", userId)
						.param("mediaType", mediaType).param("bytes", (long) contents.length).param("digest", digest)
						.param("key", stored.storageKey()).param("format", stored.format())
						.param("command", idempotencyKey)
						.param("now", OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC))
						.update();
				return findCommand(userId, idempotencyKey);
			});
		}
		catch (DuplicateKeyException exception) {
			discard(fileStorage, stored.storageKey(), mediaType);
			throw keyReused();
		}
		catch (RuntimeException exception) {
			discard(fileStorage, stored.storageKey(), mediaType);
			throw exception;
		}
		if (!outcome.id().equals(id)) {
			discard(fileStorage, stored.storageKey(), mediaType);
			return replayed(outcome, appointmentId, digest);
		}
		return view(outcome, clock.instant().plus(VIEW_TTL));
	}

	List<AppointmentDisputeResponse> attach(List<AppointmentDisputeResponse> disputes) {
		if (disputes.isEmpty()) return disputes;
		var images = jdbc.sql(SELECT + " where dispute_id in (:ids) order by created_at, id")
				.param("ids", disputes.stream().map(AppointmentDisputeResponse::id).toList())
				.query(this::map).list();
		if (images.isEmpty()) return disputes;
		var expiresAt = clock.instant().plus(VIEW_TTL);
		var byDispute = images.stream().collect(Collectors.groupingBy(StoredImage::disputeId,
				Collectors.mapping(image -> view(image, expiresAt), Collectors.toList())));
		return disputes.stream()
				.map(dispute -> dispute.withEvidenceImages(byDispute.getOrDefault(dispute.id(), List.of()))).toList();
	}

	private Target target(UUID userId, UUID appointmentId, boolean lock) {
		return jdbc.sql("""
				select d.id, d.status, d.opened_by_role
				from appointment_dispute d join appointment a on a.id=d.appointment_id
				where a.id=:appointmentId and a.user_account_id=:userId
				""" + (lock ? " for update of d" : "")).param("appointmentId", appointmentId).param("userId", userId)
				.query((row, ignored) -> new Target(row.getObject("id", UUID.class), row.getString("status"),
						row.getString("opened_by_role")))
				.optional().orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_DISPUTE_NOT_FOUND",
						"The dispute was not found"));
	}

	private Target accepting(Target target) {
		if (!"USER".equals(target.openedByRole()) || !"OPEN".equals(target.status())) {
			throw new ApiException(HttpStatus.CONFLICT, "APPOINTMENT_DISPUTE_EVIDENCE_NOT_ACCEPTED",
					"Evidence images can only be added to an open dispute the user opened");
		}
		var count = jdbc.sql("select count(*) from appointment_dispute_evidence_image where dispute_id=:id")
				.param("id", target.disputeId()).query(Long.class).single();
		if (count >= MAX_IMAGES) {
			throw new ApiException(HttpStatus.CONFLICT, "APPOINTMENT_DISPUTE_EVIDENCE_LIMIT_REACHED",
					"A dispute accepts at most three evidence images");
		}
		return target;
	}

	private EvidenceImage replayed(StoredImage replay, UUID appointmentId, String digest) {
		var sameTarget = jdbc.sql("select appointment_id from appointment_dispute where id=:id")
				.param("id", replay.disputeId()).query(UUID.class).single().equals(appointmentId);
		if (!sameTarget || !replay.contentSha256().equals(digest)) throw keyReused();
		return view(replay, clock.instant().plus(VIEW_TTL));
	}

	private ApiException keyReused() {
		return new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
				"Idempotency-Key was already used for another evidence image");
	}

	private StoredImage findCommand(UUID userId, String idempotencyKey) {
		return jdbc.sql(SELECT + " where uploaded_by_account_id=:userId and idempotency_key=:key")
				.param("userId", userId).param("key", idempotencyKey).query(this::map).optional().orElse(null);
	}

	private EvidenceImage view(StoredImage image, Instant expiresAt) {
		var fileStorage = storage.getIfAvailable();
		String url = null;
		if (fileStorage != null) {
			try {
				url = fileStorage.viewUrl(image.storageKey(), image.storageFormat(), image.mediaType(), expiresAt, false);
			}
			catch (SpecialistCredentialStorage.StorageFailure exception) {
				url = null;
			}
		}
		return new EvidenceImage(image.id(), image.mediaType(), image.fileBytes(), image.createdAt(), url,
				url == null ? null : expiresAt);
	}

	private void discard(SpecialistCredentialStorage fileStorage, String storageKey, String mediaType) {
		try {
			fileStorage.delete(storageKey, mediaType);
		}
		catch (SpecialistCredentialStorage.StorageFailure ignored) {
			return;
		}
	}

	private byte[] read(MultipartFile file) {
		if (file == null || file.isEmpty() || file.getSize() > MAX_BYTES) throw invalidImage();
		try {
			var contents = file.getBytes();
			if (contents.length == 0 || contents.length > MAX_BYTES) throw invalidImage();
			return contents;
		}
		catch (IOException exception) {
			throw invalidImage();
		}
	}

	static String detectType(byte[] bytes) {
		if (bytes.length >= 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8
				&& (bytes[2] & 0xff) == 0xff) return "image/jpeg";
		if (bytes.length >= 8 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N'
				&& bytes[3] == 'G' && bytes[4] == 0x0d && bytes[5] == 0x0a
				&& bytes[6] == 0x1a && bytes[7] == 0x0a) return "image/png";
		if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
				&& bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') return "image/webp";
		return null;
	}

	private String sha256(byte[] contents) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(contents));
		}
		catch (NoSuchAlgorithmException exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}

	private StoredImage map(java.sql.ResultSet row, int ignored) throws java.sql.SQLException {
		return new StoredImage(row.getObject("id", UUID.class), row.getObject("dispute_id", UUID.class),
				row.getString("media_type"), row.getLong("file_bytes"), row.getString("content_sha256"),
				row.getString("storage_key"), row.getString("storage_format"),
				row.getTimestamp("created_at").toInstant());
	}

	private ApiException invalidImage() {
		return new ApiException(HttpStatus.BAD_REQUEST, "APPOINTMENT_DISPUTE_EVIDENCE_INVALID",
				"Evidence image must be a JPEG, PNG or WebP file of at most 5 MB");
	}

	private ApiException storageUnavailable() {
		return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "APPOINTMENT_DISPUTE_EVIDENCE_STORAGE_UNAVAILABLE",
				"Evidence image storage is unavailable");
	}

	private static final String SELECT = """
			select id, dispute_id, media_type, file_bytes, content_sha256, storage_key, storage_format, created_at
			from appointment_dispute_evidence_image
			""";

	private record Target(UUID disputeId, String status, String openedByRole) { }
	private record StoredImage(UUID id, UUID disputeId, String mediaType, long fileBytes, String contentSha256,
			String storageKey, String storageFormat, Instant createdAt) { }
}
