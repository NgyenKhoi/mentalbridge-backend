package com.mentalbridge.care.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class IfMatchVersionTests {

	private final Supplier<ApiException> invalid = () -> new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
			"If-Match must contain a valid version");

	@Test
	void parsesAQuotedNonNegativeVersion() {
		assertThat(IfMatchVersion.parse("\"0\"", invalid)).isZero();
		assertThat(IfMatchVersion.parse("\"9223372036854775807\"", invalid)).isEqualTo(Long.MAX_VALUE);
	}

	@Test
	void rejectsMissingMalformedAndOverflowingVersions() {
		for (String value : new String[] { null, "3", "W/\"3\"", "\"-1\"", "\"text\"", "\"9223372036854775808\"",
				"\"99999999999999999999\"" }) {
			assertThatThrownBy(() -> IfMatchVersion.parse(value, invalid))
					.isInstanceOfSatisfying(ApiException.class,
							exception -> assertThat(exception.code()).isEqualTo("VALIDATION_FAILED"));
		}
	}
}
