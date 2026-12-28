package com.mentalbridge.community.feed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.support.TransactionTemplate;

import com.mentalbridge.community.configuration.CommunityMediaProperties;
import com.mentalbridge.community.feed.CommunityMediaRequests.CreateUploadIntentRequest;

@ExtendWith(OutputCaptureExtension.class)
class CommunityMediaServiceTests {

	private final Instant now = Instant.parse("2026-12-28T10:00:00Z");
	private final UUID subject = UUID.randomUUID();
	private final CommunityProfileRepository profiles = mock(CommunityProfileRepository.class);
	private final CommunityMediaRepository media = mock(CommunityMediaRepository.class);
	private final CommunityMediaStorage storage = mock(CommunityMediaStorage.class);
	private final CommunityMediaService service = new CommunityMediaService(profiles,
			media, storage,
			new CommunityMediaProperties(10_485_760, 104_857_600, 600, Duration.ofMinutes(10), Duration.ofHours(24),
					Duration.ofHours(1)),
			mock(TransactionTemplate.class), Clock.fixed(now, ZoneOffset.UTC));
	private final CommunityProfileEntity owner = new CommunityProfileEntity(UUID.randomUUID(), subject,
			"Mầm xanh", AvatarPreset.LEAF, now);

	@Test
	void newStorageKeyCannotBeLinkedToTheOwnerProfile() {
		var intent = createIntent();

		var storageKey = ArgumentCaptor.forClass(String.class);
		verify(storage).authorize(storageKey.capture(), any(), anyLong());
		assertThat(storageKey.getValue()).doesNotContain(owner.id().toString(), subject.toString())
				.isEqualTo("mentalbridge/community/" + intent.mediaId());
	}

	@Test
	void firstUploadCreatesTheProfileWithTheReadableDefaultName() {
		createIntent();

		verify(profiles).createIfAbsent(any(), eq(subject), eq("Th\u00e0nh vi\u00ean MentalBridge"), eq(now));
	}

	@Test
	void unavailableStorageDuringFinalizeIsReportedWithoutTheStorageKey(CapturedOutput output) {
		var mediaId = UUID.randomUUID();
		var storageKey = "mentalbridge/community/" + mediaId;
		when(media.findOwnedById(mediaId, subject)).thenReturn(Optional.of(new CommunityMediaEntity(mediaId, owner,
				CommunityMediaEntity.Type.IMAGE, storageKey, "image/jpeg", 1234, now.plusSeconds(60),
				"media-upload-unit-0002", "fingerprint", now)));
		when(storage.inspect(storageKey, CommunityMediaEntity.Type.IMAGE)).thenThrow(
				new CommunityMediaStorage.StorageUnavailableException(new IllegalStateException("provider detail")));

		assertThatThrownBy(() -> service.finalizeUpload(subject, mediaId))
				.isInstanceOf(com.mentalbridge.community.shared.CommunityApiException.class);

		assertThat(output).contains("code=MEDIA_STORAGE_UNAVAILABLE exception=IllegalStateException")
				.doesNotContain(storageKey, subject.toString(), owner.id().toString(), "provider detail");
	}

	private CommunityMediaResponses.UploadIntent createIntent() {
		when(profiles.findByAccountSubjectForUpdate(subject)).thenReturn(Optional.of(owner));
		when(storage.authorize(anyString(), any(), anyLong())).thenReturn(
				new CommunityMediaStorage.UploadAuthorization(URI.create("https://api.cloudinary.test/upload"), Map.of()));
		return service.createIntent(subject, "media-upload-unit-0001",
				new CreateUploadIntentRequest("photo.jpg", CommunityMediaEntity.Type.IMAGE, "image/jpeg", 1234));
	}
}
