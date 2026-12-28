package com.mentalbridge.care.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.Test;

class ConsultationBriefAiDraftClientPropertiesTests {

	@Test
	void rootEnvironmentTemplateBindsDocumentedDraftTimeouts() throws IOException {
		var properties = new ConsultationBriefAiDraftClientProperties(templateValue("JOURNAL_AI_CONSULTATION_BRIEF_DRAFT_BASE_URL"),
				Duration.parse(templateValue("JOURNAL_AI_CONSULTATION_BRIEF_DRAFT_CONNECT_TIMEOUT")),
				Duration.parse(templateValue("JOURNAL_AI_CONSULTATION_BRIEF_DRAFT_READ_TIMEOUT")));

		assertThat(properties.readTimeout()).isEqualTo(Duration.ofSeconds(8));
	}

	@Test
	void rejectsReadTimeoutAboveTenSeconds() {
		assertThatThrownBy(() -> new ConsultationBriefAiDraftClientProperties("", Duration.ofMillis(500),
				Duration.ofSeconds(12)))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessage("readTimeout must be between PT0S and PT10S");
	}

	private static String templateValue(String key) throws IOException {
		return Files.readAllLines(Path.of("..", ".env.example"))
			.stream()
			.filter(line -> line.startsWith(key + "="))
			.map(line -> line.substring(key.length() + 1))
			.findFirst()
			.orElseThrow(() -> new AssertionError(key + " is missing from the root .env.example"));
	}
}
