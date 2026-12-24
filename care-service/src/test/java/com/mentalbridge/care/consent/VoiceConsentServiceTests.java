package com.mentalbridge.care.consent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.HexFormat;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.mentalbridge.care.profile.UserProfileEntity;
import com.mentalbridge.care.profile.UserProfileRepository;

class VoiceConsentServiceTests {
	private final ConsentDecisionRepository decisions = mock(ConsentDecisionRepository.class);
	private final UserProfileRepository profiles = mock(UserProfileRepository.class);
	private final Instant now = Instant.parse("2026-11-02T10:00:00Z");
	private final UUID owner = UUID.randomUUID();
	private VoiceConsentService service;

	@BeforeEach
	void configure() throws Exception {
		service = new VoiceConsentService(decisions, profiles,
				new VoiceConsentProperties("", "synthetic-voice-hmac-at-least-32-characters"),
				Clock.fixed(now, ZoneOffset.UTC));
	}

	@Test
	void publishesTheExactApprovedImmutableVietnameseNotice() throws Exception {
		assertThat(service.disclosure().disclosureText()).isEqualTo(Files.readString(
				Path.of("src", "main", "resources", "consent", VoiceConsentService.VERSION + ".txt")).strip());
		assertThat(service.disclosure().consentVersion()).isEqualTo("ai-voice-processing-capstone-v3");
		assertThat(service.disclosure().publishedAt()).isEqualTo(Instant.parse("2026-12-18T00:00:00Z"));
		assertThat(service.disclosure().language()).isEqualTo("vi-VN");
		assertThat(service.disclosure().disclosureText()).contains("tối đa bốn cặp tin nhắn", "không kèm bối cảnh",
				"không tự đọc nhật ký", "không bị sao chép vào lịch sử Voice", "v1 hoặc v2 cần đọc và đồng ý v3");
	}

	@Test
	void retainsTheUnchangedHistoricalV1Notice() throws Exception {
		var policy = Files.readAllLines(Path.of("..", "docs", "policies", "companion-voice-policy-v1.md"));
		var lines = policy.stream().filter(line -> line.startsWith(">"))
				.map(line -> line.replaceFirst("^> ?", "").replaceAll("^\\*\\*|\\*\\*$", "")).toList();
		assertThat(Files.readString(Path.of("src", "main", "resources", "consent", VoiceConsentService.LEGACY_VERSION + ".txt")).replace("\r\n", "\n").strip())
				.isEqualTo(String.join("\n", lines).strip());
	}

	@Test
	void missingOrOutdatedVoiceDecisionNeverBecomesAGrant() {
		when(decisions.findFirstByUserIdAndConsentTypeOrderByDecidedAtDescIdDesc(owner, "AI_VOICE_PROCESSING"))
				.thenReturn(Optional.empty()).thenReturn(Optional.of(decision("AI_VOICE_PROCESSING", VoiceConsentService.LEGACY_VERSION, true)));
		assertThat(service.current(owner).current()).isFalse();
		assertThat(service.current(owner).granted()).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "ai-voice-processing-capstone-v1", "ai-voice-processing-capstone-v2" })
	void legacyVoiceGrantRequiresFreshV3ConsentAndCannotAuthorizeEvenWithCurrentTextConsent(String version) {
		when(decisions.findFirstByUserIdAndConsentTypeOrderByDecidedAtDescIdDesc(owner, "AI_PROCESSING"))
				.thenReturn(Optional.of(decision("AI_PROCESSING", AiProcessingDisclosureService.VERSION, true)));
		when(decisions.findFirstByUserIdAndConsentTypeOrderByDecidedAtDescIdDesc(owner, "AI_VOICE_PROCESSING"))
				.thenReturn(Optional.of(decision("AI_VOICE_PROCESSING", version, true)));
		var current = service.current(owner);
		assertThat(current.consentVersion()).isEqualTo(VoiceConsentService.VERSION);
		assertThat(current.current()).isFalse();
		assertThat(current.granted()).isFalse();
		var authority = service.authorize(owner, UUID.randomUUID());
		assertThat(authority.voiceConsentVersion()).isEqualTo(VoiceConsentService.VERSION);
		assertThat(authority.aiProcessingGranted()).isTrue();
		assertThat(authority.voiceProcessingGranted()).isFalse();
		assertThat(authority.authorized()).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "ai-voice-processing-capstone-v1", "ai-voice-processing-capstone-v2" })
	void legacyReplayRetainsItsVersionAndNeverAppendsOrBecomesCurrentV3Authority(String version) throws Exception {
		prepareRecord();
		var key = UUID.randomUUID().toString();
		assertThatThrownBy(() -> service.record(owner, key, version, true))
				.isInstanceOfSatisfying(VoiceApiException.class, exception -> assertThat(exception.code()).isEqualTo("INVALID_REQUEST"));
		var storedKey = ArgumentCaptor.forClass(String.class);
		verify(decisions).findByUserIdAndConsentTypeAndIdempotencyKey(eq(owner), eq("AI_VOICE_PROCESSING"), storedKey.capture());
		var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
				("AI_VOICE_PROCESSING|" + version + "|true").getBytes(StandardCharsets.UTF_8)));
		var historical = new ConsentDecisionEntity(owner, "AI_VOICE_PROCESSING", version,
				true, storedKey.getValue(), hash, now.minusSeconds(86400));
		when(decisions.findByUserIdAndConsentTypeAndIdempotencyKey(owner, "AI_VOICE_PROCESSING", storedKey.getValue()))
				.thenReturn(Optional.of(historical));
		var replay = service.record(owner, key, version, true);
		assertThat(replay.consentVersion()).isEqualTo(version);
		assertThat(replay.current()).isFalse();
		assertThat(replay.granted()).isTrue();
		assertThat(replay.acceptedAt()).isEqualTo(historical.decidedAt());
		assertThatThrownBy(() -> service.record(owner, key, VoiceConsentService.VERSION, true))
				.isInstanceOfSatisfying(VoiceApiException.class, exception -> assertThat(exception.code()).isEqualTo("IDEMPOTENCY_CONFLICT"));
		verify(decisions, times(0)).saveAndFlush(any());
	}

	@Test
	void retainsTheHistoricalV2NoticeAlongsideV3() throws Exception {
		assertThat(Files.readString(Path.of("src", "main", "resources", "consent", "ai-voice-processing-capstone-v2.txt")))
				.contains("tối đa hai cặp tin nhắn", "đồng ý v2 trước khi gọi lại")
				.doesNotContain("tối đa bốn cặp", "đồng ý v3");
	}

	@Test
	void authorizesOnlyBothCurrentIndependentGrantsAndEchoesExactBinding() {
		var session = UUID.randomUUID();
		when(decisions.findFirstByUserIdAndConsentTypeOrderByDecidedAtDescIdDesc(owner, "AI_PROCESSING"))
				.thenReturn(Optional.empty())
				.thenReturn(Optional.of(decision("AI_PROCESSING", AiProcessingDisclosureService.VERSION, true)))
				.thenReturn(Optional.of(decision("AI_PROCESSING", "old-ai-v0", true)))
				.thenReturn(Optional.of(decision("AI_PROCESSING", AiProcessingDisclosureService.VERSION, false)));
		when(decisions.findFirstByUserIdAndConsentTypeOrderByDecidedAtDescIdDesc(owner, "AI_VOICE_PROCESSING"))
				.thenReturn(Optional.of(decision("AI_VOICE_PROCESSING", VoiceConsentService.VERSION, true)));
		assertThat(service.authorize(owner, session).authorized()).isFalse();
		var granted = service.authorize(owner, session);
		assertThat(granted.authorized()).isTrue();
		assertThat(granted.ownerId()).isEqualTo(owner);
		assertThat(granted.voiceSessionId()).isEqualTo(session);
		assertThat(granted.purpose()).isEqualTo("AI_COMPANION_VOICE");
		assertThat(granted.checkedAt()).isEqualTo(now);
		assertThat(service.authorize(owner, session).authorized()).isFalse();
		assertThat(service.authorize(owner, session).authorized()).isFalse();
	}

	@Test
	void aTextGrantAloneCannotAuthorizeVoiceAndVoiceWithdrawalStopsIt() {
		when(decisions.findFirstByUserIdAndConsentTypeOrderByDecidedAtDescIdDesc(owner, "AI_PROCESSING"))
				.thenReturn(Optional.of(decision("AI_PROCESSING", AiProcessingDisclosureService.VERSION, true)));
		when(decisions.findFirstByUserIdAndConsentTypeOrderByDecidedAtDescIdDesc(owner, "AI_VOICE_PROCESSING"))
				.thenReturn(Optional.empty())
				.thenReturn(Optional.of(decision("AI_VOICE_PROCESSING", VoiceConsentService.VERSION, false)));
		assertThat(service.authorize(owner, UUID.randomUUID()).authorized()).isFalse();
		assertThat(service.authorize(owner, UUID.randomUUID()).authorized()).isFalse();
		verify(decisions, never()).findFirstByUserIdAndConsentTypeOrderByDecidedAtDescIdDesc(owner, "AI_CONTEXT_PROCESSING");
	}

	@Test
	void recordsVoiceSeparatelyWithOwnerBoundHmacAndReplaysWithoutAnotherWrite() {
		prepareRecord();
		var key = UUID.randomUUID().toString();
		var first = service.record(owner, key, VoiceConsentService.VERSION, true);
		var saved = ArgumentCaptor.forClass(ConsentDecisionEntity.class);
		verify(decisions).saveAndFlush(saved.capture());
		var stored = ArgumentCaptor.forClass(String.class);
		verify(decisions).findByUserIdAndConsentTypeAndIdempotencyKey(eq(owner), eq("AI_VOICE_PROCESSING"), stored.capture());
		assertThat(stored.getValue()).matches("[0-9a-f]{64}").doesNotContain(key);
		assertThat(saved.getValue().consentType()).isEqualTo("AI_VOICE_PROCESSING");
		assertThat(saved.getValue().requestHash()).matches("[0-9a-f]{64}");
		assertThat(first.acceptedAt()).isEqualTo(now);
		when(decisions.findByUserIdAndConsentTypeAndIdempotencyKey(owner, "AI_VOICE_PROCESSING", stored.getValue()))
				.thenReturn(Optional.of(saved.getValue()));
		assertThat(service.record(owner, key, VoiceConsentService.VERSION, true)).isEqualTo(first);
		assertThatThrownBy(() -> service.record(owner, key, VoiceConsentService.VERSION, false))
				.isInstanceOfSatisfying(VoiceApiException.class,
						exception -> assertThat(exception.code()).isEqualTo("IDEMPOTENCY_CONFLICT"));
		verify(decisions, times(1)).saveAndFlush(any());
	}

	@Test
	void withdrawalIsAvailableWithoutTextGrantAndCannotLoseATimestampTie() {
		prepareRecord();
		when(decisions.findFirstByUserIdAndConsentTypeOrderByDecidedAtDescIdDesc(owner, "AI_VOICE_PROCESSING"))
				.thenReturn(Optional.of(decision("AI_VOICE_PROCESSING", VoiceConsentService.VERSION, true)));
		var withdrawn = service.record(owner, UUID.randomUUID().toString(), VoiceConsentService.VERSION, false);
		assertThat(withdrawn.granted()).isFalse();
		assertThat(withdrawn.revokedAt()).isEqualTo(now.plusNanos(1000));
		assertThat(withdrawn.acceptedAt()).isNull();
	}

	@Test
	void rejectsAnotherDisclosureAndMissingProfileWithoutCreatingConsent() {
		assertThatThrownBy(() -> service.record(owner, UUID.randomUUID().toString(), "ai-processing-capstone-v2", true))
				.isInstanceOfSatisfying(VoiceApiException.class, exception -> assertThat(exception.code()).isEqualTo("INVALID_REQUEST"));
		assertThatThrownBy(() -> service.record(owner, UUID.randomUUID().toString(), VoiceConsentService.VERSION, true))
				.isInstanceOfSatisfying(VoiceApiException.class, exception -> assertThat(exception.code()).isEqualTo("INVALID_REQUEST"));
		verify(decisions, times(0)).saveAndFlush(any());
	}

	@Test
	void dedicatedServiceCredentialIsDisabledWhenEmptyAndNeverAcceptsOtherCredentials() {
		var properties = new VoiceConsentProperties("synthetic-care-service-token-at-least-32-characters", "synthetic-hmac-at-least-32-characters");
		assertThat(properties.authorizes("synthetic-care-service-token-at-least-32-characters")).isTrue();
		assertThat(properties.authorizes("synthetic-worker-token-at-least-32-characters")).isFalse();
		assertThat(properties.authorizes(null)).isFalse();
		assertThat(new VoiceConsentProperties("", "synthetic-hmac-at-least-32-characters").authorizes("")).isFalse();
		assertThat(properties.toString()).doesNotContain("synthetic");
		assertThatThrownBy(() -> properties.requireDistinctCredential(properties.journalServiceToken()))
				.isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("synthetic");
		assertThatThrownBy(() -> new VoiceConsentProperties("synthetic-hmac-at-least-32-characters",
				"synthetic-hmac-at-least-32-characters").requireDistinctCredential(""))
				.isInstanceOf(IllegalArgumentException.class);
		properties.requireDistinctCredential("different-purpose-at-least-32-characters");
		new VoiceConsentProperties("", "synthetic-hmac-at-least-32-characters").requireDistinctCredential("");
		try (var validator = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
			assertThat(validator.getValidator().validate(new VoiceConsentProperties("short", "short"))).hasSize(2);
		}
	}

	private void prepareRecord() {
		when(profiles.findByIdForUpdate(owner)).thenReturn(Optional.of(mock(UserProfileEntity.class)));
		when(decisions.findByUserIdAndConsentTypeAndIdempotencyKey(eq(owner), anyString(), anyString()))
				.thenReturn(Optional.empty());
		when(decisions.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
	}

	private ConsentDecisionEntity decision(String type, String version, boolean granted) {
		return new ConsentDecisionEntity(owner, type, version, granted, "synthetic-consent-key", "a".repeat(64), now);
	}
}
