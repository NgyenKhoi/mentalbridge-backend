package com.mentalbridge.care.safetydirectory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.ProviderRequest;
import com.mentalbridge.care.safetydirectory.SafetyDirectoryContract.State;

@Component
public class SafetyDirectoryClient {
	private static final Logger LOGGER = LoggerFactory.getLogger(SafetyDirectoryClient.class);

	private final ContentSafetyDirectoryHttpClient httpClient;
	private final Clock clock;

	public SafetyDirectoryClient(ContentSafetyDirectoryHttpClient httpClient, Clock clock) {
		this.httpClient = httpClient;
		this.clock = clock;
	}

	public LookupResult lookup(String correlationId, ProviderRequest request) {
		try {
			var provider = httpClient.lookup(correlationId, request);
			var state = providerState(provider);
			List<SafetyDirectoryContract.Entry> entries = state == State.RESULTS
					? validatedEntries(provider.entries()) : List.of();
			if (state == State.RESULTS && entries.isEmpty()) state = State.UNAVAILABLE;
			return new LookupResult(state, entries);
		}
		catch (RuntimeException exception) {
			LOGGER.warn("safety_directory_lookup_failed correlationId={} category={}",
					validUuid(correlationId) ? correlationId : "invalid", exception.getClass().getSimpleName());
			return new LookupResult(State.UNAVAILABLE, List.of());
		}
	}

	private State providerState(SafetyDirectoryContract.ProviderResponse provider) {
		if (provider == null || provider.state() == null) return State.UNAVAILABLE;
		return switch (provider.state()) {
			case "RESULTS", "EMPTY", "INVALID_AREA" -> State.valueOf(provider.state());
			default -> State.UNAVAILABLE;
		};
	}

	private List<SafetyDirectoryContract.Entry> validatedEntries(List<SafetyDirectoryContract.Entry> entries) {
		if (entries == null || entries.isEmpty() || entries.size() > 100
				|| entries.stream().anyMatch(entry -> !isCurrentEntry(entry))) {
			throw new IllegalArgumentException("Content returned an unsafe directory response");
		}
		return List.copyOf(entries);
	}

	private boolean isCurrentEntry(SafetyDirectoryContract.Entry entry) {
		if (entry == null || !validUuid(entry.directoryEntryId()) || invalidLength(entry.name(), 200)
				|| blank(entry.type())
				|| blank(entry.phone()) || blank(entry.sourceName()) || blank(entry.sourceReference())
				|| entry.phone().length() > 64 || entry.sourceName().length() > 200
				|| entry.sourceReference().length() > 2000 || blank(entry.reviewedAt())
				|| blank(entry.verifiedAt()) || entry.coverage() == null || entry.coverage().isEmpty()
				|| entry.coverage().size() > 100) {
			return false;
		}
		if (entry.distanceKm() != null && (!Double.isFinite(entry.distanceKm()) || entry.distanceKm() < 0)) {
			return false;
		}
		if (entry.location() != null && (!SafetyDirectoryService.coordinate(entry.location().latitude(), 90)
				|| !SafetyDirectoryService.coordinate(entry.location().longitude(), 180))) {
			return false;
		}
		try {
			var reviewedAt = Instant.parse(entry.reviewedAt());
			var verifiedAt = Instant.parse(entry.verifiedAt());
			var now = clock.instant();
			boolean knownType = entry.type().equals("FACILITY") || entry.type().equals("HOTLINE");
			boolean facilityHasAddress = !entry.type().equals("FACILITY")
					|| (present(entry.address()) && entry.address().trim().length() <= 500);
			return knownType && facilityHasAddress && !reviewedAt.isAfter(now) && !verifiedAt.isAfter(now)
					&& now.isBefore(verifiedAt.plus(Duration.ofDays(90)));
		}
		catch (RuntimeException exception) {
			return false;
		}
	}

	private static boolean present(String value) { return value != null && !value.isBlank(); }
	private static boolean blank(String value) { return value == null || value.isBlank(); }
	private static boolean invalidLength(String value, int maximum) {
		return blank(value) || value.trim().length() > maximum;
	}
	private static boolean validUuid(String value) {
		try {
			UUID.fromString(value);
			return true;
		}
		catch (RuntimeException exception) {
			return false;
		}
	}

	public record LookupResult(State state, List<SafetyDirectoryContract.Entry> entries) { }
}
