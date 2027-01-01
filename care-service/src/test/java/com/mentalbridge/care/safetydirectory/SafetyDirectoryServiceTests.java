package com.mentalbridge.care.safetydirectory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.List;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.LookupRequest;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.ProviderResponse;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.State;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.Trigger;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.Location;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.ProviderRequest;
import com.mentalbridge.care.shared.ApiException;

class SafetyDirectoryServiceTests {
	private static final Instant NOW = Instant.parse("2026-09-18T00:00:00Z");
	private final ContentSafetyDirectoryHttpClient client = mock(ContentSafetyDirectoryHttpClient.class);
	private final SafetyDirectoryService service = new SafetyDirectoryService(
			new SafetyDirectoryClient(client, Clock.fixed(NOW, ZoneOffset.UTC)));

	@Test
	void roundsLocationAndMapsDistanceWithoutEchoingCoordinates() {
		var current = new SafetyDirectoryContract.Entry(
				"123e4567-e89b-42d3-a456-426614174000", "Synthetic facility", "FACILITY",
				"not-dialable", "Synthetic address", List.of(new Object()), "Synthetic source",
				"controlled-test-reference", "2026-09-01T00:00:00Z", "2026-09-01T00:00:00Z", 1.25, null);
		when(client.lookup(any(), any())).thenReturn(new ProviderResponse("RESULTS", "ignored", List.of(current)));
		var result = service.lookup(new LookupRequest(Trigger.HELP_NOW, null, null, null,
				new Location(10.77777, 106.66666)), "correlation");
		verify(client).lookup("correlation", new ProviderRequest(null, null, null, new Location(10.78, 106.67)));
		assertThat(result.state()).isEqualTo(State.RESULTS);
		assertThat(result.entries().getFirst().distanceKm()).isEqualTo(1.25);
		assertThat(result.areaWording()).isEqualTo("Cơ sở gần vị trí bạn chia sẻ");
		assertThat(result.toString()).doesNotContain("10.77777", "106.66666", "latitude", "longitude");
	}

	@Test
	void rejectsInvalidCoordinatesAndAmbiguousInputsBeforeCallingContent() {
		for (var location : List.of(new Location(null, 0.0), new Location(0.0, null),
				new Location(Double.NaN, 0.0), new Location(0.0, Double.POSITIVE_INFINITY),
				new Location(90.12345, 0.0), new Location(-90.12345, 0.0),
				new Location(0.0, 180.54321), new Location(0.0, -180.54321))) {
			assertThatThrownBy(() -> service.lookup(new LookupRequest(Trigger.HELP_NOW, null, null, null, location), "c"))
					.isInstanceOf(ApiException.class).hasMessage("Invalid safety directory lookup");
		}
		for (var request : List.of(
				new LookupRequest(Trigger.HELP_NOW, "79", null, null, new Location(0.0, 0.0)),
				new LookupRequest(Trigger.HELP_NOW, null, null, "Hà Nội", new Location(0.0, 0.0)),
				new LookupRequest(Trigger.HELP_NOW, null, "760", null, new Location(0.0, 0.0)),
				new LookupRequest(Trigger.HELP_NOW, null, null, null, null))) {
			assertThatThrownBy(() -> service.lookup(request, "c")).isInstanceOf(ApiException.class);
		}
		verifyNoInteractions(client);
	}

	@Test
	void acceptsCoordinateBoundariesAndKeepsFallbackOnProviderFailure() {
		when(client.lookup(any(), any())).thenThrow(new RuntimeException("private provider payload"));
		for (var location : List.of(new Location(-90.0, -180.0), new Location(90.0, 180.0), new Location(0.0, 0.0))) {
			var result = service.lookup(new LookupRequest(Trigger.POSITIVE_ITEM_9, null, null, null, location), "c");
			assertThat(result.state()).isEqualTo(State.UNAVAILABLE);
			assertThat(result.entries()).isEmpty();
			assertThat(result.safetyGuidance()).isNotBlank();
			assertThat(result.toString()).doesNotContain("private provider payload");
		}
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void logsOnlyCategoryAndCorrelationWhenTheLookupFails(CapturedOutput output) {
		when(client.lookup(any(), any())).thenThrow(new IllegalStateException("private provider payload"));
		var correlationId = "123e4567-e89b-42d3-a456-426614174001";
		service.lookup(new LookupRequest(Trigger.HELP_NOW, null, null, "Synthetic manual area", null), correlationId);
		service.lookup(new LookupRequest(Trigger.HELP_NOW, null, null, null, new Location(10.77777, 106.66666)),
				"10.77777,106.66666");
		assertThat(output.getAll()).contains("safety_directory_lookup_failed correlationId=" + correlationId
				+ " category=IllegalStateException", "correlationId=invalid")
				.doesNotContain("private provider payload", "Synthetic manual area", "10.7", "106.6");
	}

	@Test
	void disablesFeignPayloadLogging() {
		assertThat(new SafetyDirectoryFeignConfiguration().safetyDirectoryLogLevel()).isEqualTo(feign.Logger.Level.NONE);
	}

	@Test
	void returnsCurrentProviderResultsWithReviewedSafetyCopy() {
		var current = new SafetyDirectoryContract.Entry(
				"123e4567-e89b-42d3-a456-426614174000", "Synthetic facility", "FACILITY",
				"not-dialable", "Synthetic address", List.of(new Object()), "Synthetic source",
				"controlled-test-reference", "2026-09-01T00:00:00Z", "2026-09-01T00:00:00Z", null, new Location(10.75246, 106.67829));
		when(client.lookup(any(), any())).thenReturn(new ProviderResponse("RESULTS", "ignored", List.of(current)));
		var result = service.lookup(new LookupRequest(Trigger.HELP_NOW, "79", null, null, null), "correlation");
		assertThat(result.entries().getFirst().location()).isEqualTo(new Location(10.75246, 106.67829));
		assertThat(result.state()).isEqualTo(State.RESULTS);
		assertThat(result.entries()).containsExactly(current);
		assertThat(result.areaWording()).isEqualTo("Cơ sở trong khu vực đã chọn");
		assertThat(result.safetyGuidance()).contains("dịch vụ khẩn cấp");
		assertThat(result.limitation()).contains("không tự động liên hệ bên thứ ba");
	}

	@Test
	void returnsSynchronousFallbackWhenDirectoryIsUnavailable() {
		when(client.lookup(any(), any())).thenThrow(new RuntimeException("timeout"));
		var result = service.lookup(new LookupRequest(Trigger.POSITIVE_ITEM_9, null, null, "Hà Nội", null), "correlation");
		assertThat(result.state()).isEqualTo(State.UNAVAILABLE);
		assertThat(result.entries()).isEmpty();
		assertThat(result.safetyGuidance()).isNotBlank();
	}

	@Test
	void failsClosedWhenProviderReturnsMalformedCurrentEntry() {
		var malformed = new SafetyDirectoryContract.Entry(
				"entry", "Synthetic facility", "FACILITY", "not-dialable", "Synthetic address",
				List.of(), "Synthetic source", "controlled-test-reference", "not-a-timestamp",
				"2026-09-01T00:00:00Z", null, null);
		when(client.lookup(any(), any())).thenReturn(new ProviderResponse("RESULTS", "ignored", List.of(malformed)));

		var result = service.lookup(new LookupRequest(Trigger.HELP_NOW, "79", null, null, null), "correlation");

		assertThat(result.state()).isEqualTo(State.UNAVAILABLE);
		assertThat(result.entries()).isEmpty();
		assertThat(result.safetyGuidance()).isNotBlank();
	}

	@Test
	void failsClosedWhenProviderReturnsAnImpossibleFacilityLocation() {
		for (var location : List.of(new Location(91.0, 0.0), new Location(0.0, Double.NaN), new Location(null, 106.0))) {
			var entry = new SafetyDirectoryContract.Entry(
					"123e4567-e89b-42d3-a456-426614174000", "Synthetic facility", "FACILITY",
					"not-dialable", "Synthetic address", List.of(new Object()), "Synthetic source",
					"controlled-test-reference", "2026-09-01T00:00:00Z", "2026-09-01T00:00:00Z", null, location);
			when(client.lookup(any(), any())).thenReturn(new ProviderResponse("RESULTS", "ignored", List.of(entry)));
			assertThat(service.lookup(new LookupRequest(Trigger.HELP_NOW, "79", null, null, null), "c").state())
					.isEqualTo(State.UNAVAILABLE);
		}
	}

	@Test
	void rejectsStaleEntriesAtTheNinetyDayBoundary() {
		var stale = new SafetyDirectoryContract.Entry(
				"123e4567-e89b-42d3-a456-426614174000", "Synthetic facility", "FACILITY",
				"not-dialable", "Synthetic address", List.of(new Object()), "Synthetic source",
				"controlled-test-reference", "2026-06-20T00:00:00Z", "2026-06-20T00:00:00Z", null, null);
		when(client.lookup(any(), any())).thenReturn(new ProviderResponse("RESULTS", "ignored", List.of(stale)));

		var result = service.lookup(new LookupRequest(Trigger.HELP_NOW, "79", null, null, null), "correlation");

		assertThat(result.state()).isEqualTo(State.UNAVAILABLE);
		assertThat(result.entries()).isEmpty();
	}

	@Test
	void rejectsMissingOrAmbiguousManualAreaInput() {
		assertThatThrownBy(() -> service.lookup(new LookupRequest(Trigger.HELP_NOW, "79", null, "Hà Nội", null), "c"))
				.isInstanceOf(ApiException.class);
	}

	@Test
	void controllerMarksSafetyResponsesNoStore() {
		when(client.lookup(any(), any())).thenReturn(new ProviderResponse("EMPTY", "ignored", List.of()));
		var response = new SafetyDirectoryController(service)
				.lookup(new LookupRequest(Trigger.HELP_NOW, "79", null, null, null), null);
		assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
	}
}
