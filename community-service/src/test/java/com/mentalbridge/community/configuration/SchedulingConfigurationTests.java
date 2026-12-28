package com.mentalbridge.community.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;

class SchedulingConfigurationTests {

	@Test
	void everyScheduledJobHasItsOwnThreadAndKafkaMetadataWaitsAreBounded() throws Exception {
		var main = new YamlPropertySourceLoader()
				.load("main", new FileSystemResource("src/main/resources/application.yml")).getFirst();

		assertThat(main.getProperty("spring.task.scheduling.pool.size")).isEqualTo(scheduledJobs());
		assertThat(main.getProperty("spring.kafka.producer.properties.max.block.ms")).isEqualTo(2000);
	}

	private int scheduledJobs() throws Exception {
		try (var sources = Files.walk(Path.of("src/main/java"))) {
			var count = 0;
			for (var source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
				count += (int) Pattern.compile("@Scheduled\\(").matcher(Files.readString(source)).results().count();
			}
			return count;
		}
	}
}
