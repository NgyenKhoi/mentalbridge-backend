package com.mentalbridge.consultation.earnings;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.JsonNode;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

public record CreatePayoutRequest(@NotNull UUID destinationId, @PositiveOrZero Long amountVnd) {

	@JsonCreator
	public static CreatePayoutRequest from(@JsonProperty("destinationId") UUID destinationId,
			@JsonProperty("amountVnd") JsonNode amountVnd) {
		if (amountVnd != null && (!amountVnd.isIntegralNumber() || !amountVnd.canConvertToLong()))
			throw new IllegalArgumentException("amountVnd must be a whole VND integer");
		return new CreatePayoutRequest(destinationId, amountVnd == null ? null : amountVnd.longValue());
	}
}
