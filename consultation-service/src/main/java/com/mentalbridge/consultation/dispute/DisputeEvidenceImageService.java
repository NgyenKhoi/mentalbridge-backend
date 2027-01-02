package com.mentalbridge.consultation.dispute;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.mentalbridge.consultation.dispute.AppointmentDisputeRepository.EvidenceTarget;
import com.mentalbridge.consultation.dispute.AppointmentDisputeRepository.StoredImage;
import com.mentalbridge.consultation.dispute.AppointmentDisputeResponse.EvidenceImage;
import com.mentalbridge.consultation.shared.ApiException;
import com.mentalbridge.consultation.specialist.SpecialistCredentialStorage;

@Service
public class DisputeEvidenceImageService {

	static final int MAX_IMAGES = 3;
	static final long MAX_BYTES = 5L * 1024 * 1024;
	private static final Duration VIEW_TTL = Duration.ofMinutes(5);

	private final AppointmentDisputeRepository repository;
	private final ObjectProvider<SpecialistCredentialStorage> storage;
	private final TransactionTemplate transactions;
	private final Clock clock;

	DisputeEvidenceImageService(AppointmentDisputeRepository repository, ObjectProvider<SpecialistCredentialStorage> storage,
			TransactionTemplate transactions, Clock clock) {
		this.repository = repository;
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
				repository.insertEvidenceImage(id, target.disputeId(), userId, mediaType, (long) contents.length, digest,
						stored.storageKey(), stored.format(), idempotencyKey, clock.instant());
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
		var images = repository.evidenceImagesOf(disputes.stream().map(AppointmentDisputeResponse::id).toList());
		if (images.isEmpty()) return disputes;
		var expiresAt = clock.instant().plus(VIEW_TTL);
		var byDispute = images.stream().collect(Collectors.groupingBy(StoredImage::disputeId,
				Collectors.mapping(image -> view(image, expiresAt), Collectors.toList())));
		return disputes.stream()
				.map(dispute -> dispute.withEvidenceImages(byDispute.getOrDefault(dispute.id(), List.of()))).toList();
	}

	private EvidenceTarget target(UUID userId, UUID appointmentId, boolean lock) {
		return repository.findEvidenceTarget(userId, appointmentId, lock)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_DISPUTE_NOT_FOUND",
						"The dispute was not found"));
	}

	private EvidenceTarget accepting(EvidenceTarget target) {
		if (!"USER".equals(target.openedByRole()) || !"OPEN".equals(target.status())) {
			throw new ApiException(HttpStatus.CONFLICT, "APPOINTMENT_DISPUTE_EVIDENCE_NOT_ACCEPTED",
					"Evidence images can only be added to an open dispute the user opened");
		}
		var count = repository.countEvidenceImages(target.disputeId());
		if (count >= MAX_IMAGES) {
			throw new ApiException(HttpStatus.CONFLICT, "APPOINTMENT_DISPUTE_EVIDENCE_LIMIT_REACHED",
					"A dispute accepts at most three evidence images");
		}
		return target;
	}

	private EvidenceImage replayed(StoredImage replay, UUID appointmentId, String digest) {
		var sameTarget = repository.appointmentIdOf(replay.disputeId()).equals(appointmentId);
		if (!sameTarget || !replay.contentSha256().equals(digest)) throw keyReused();
		return view(replay, clock.instant().plus(VIEW_TTL));
	}

	private ApiException keyReused() {
		return new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
				"Idempotency-Key was already used for another evidence image");
	}

	private StoredImage findCommand(UUID userId, String idempotencyKey) {
		return repository.findEvidenceCommand(userId, idempotencyKey).orElse(null);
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

	private ApiException invalidImage() {
		return new ApiException(HttpStatus.BAD_REQUEST, "APPOINTMENT_DISPUTE_EVIDENCE_INVALID",
				"Evidence image must be a JPEG, PNG or WebP file of at most 5 MB");
	}

	private ApiException storageUnavailable() {
		return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "APPOINTMENT_DISPUTE_EVIDENCE_STORAGE_UNAVAILABLE",
				"Evidence image storage is unavailable");
	}

}
