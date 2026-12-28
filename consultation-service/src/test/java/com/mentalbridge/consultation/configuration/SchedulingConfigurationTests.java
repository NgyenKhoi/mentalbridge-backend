package com.mentalbridge.consultation.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import com.mentalbridge.consultation.appointment.AppointmentNotificationProperties;

class SchedulingConfigurationTests {

	private final Binder binder = applicationBinder();

	@Test
	void blockedRelaysLeaveSchedulerThreadsForOtherJobs() {
		assertThat(binder.bindOrCreate("spring.task.scheduling", TaskSchedulingProperties.class).getPool().getSize())
				.isEqualTo(4);
	}

	@Test
	void producerGivesUpOnBrokerMetadataWithinTheRelaySendTimeout() {
		var sendTimeout = binder.bind("mentalbridge.consultation.appointment-notifications",
				AppointmentNotificationProperties.class).get().sendTimeout();

		assertThat(binder.bind("spring.kafka", KafkaProperties.class).get().buildProducerProperties())
				.hasEntrySatisfying(ProducerConfig.MAX_BLOCK_MS_CONFIG,
						value -> assertThat(Long.parseLong(value.toString())).isEqualTo(sendTimeout.toMillis()));
	}

	private static Binder applicationBinder() {
		try {
			var environment = new StandardEnvironment();
			new YamlPropertySourceLoader().load("main-application",
					new FileSystemResource("src/main/resources/application.yml"))
					.forEach(environment.getPropertySources()::addLast);
			return Binder.get(environment);
		}
		catch (IOException exception) {
			throw new IllegalStateException(exception);
		}
	}
}
