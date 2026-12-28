package com.mentalbridge.identity.registration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.http.client.autoconfigure.HttpClientAutoConfiguration;
import org.springframework.boot.http.client.autoconfigure.imperative.ImperativeHttpClientAutoConfiguration;
import org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.FileSystemResource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import com.mentalbridge.identity.authentication.GoogleSignInException;
import com.mentalbridge.identity.authentication.GoogleTokenExchange;
import com.mentalbridge.identity.configuration.GoogleSignInProperties;
import com.mentalbridge.identity.configuration.VerificationDeliveryAsyncConfiguration;
import com.mentalbridge.identity.configuration.VerificationDeliveryProperties;
import com.mentalbridge.identity.credential.CredentialDeliveryListener;
import com.mentalbridge.identity.credential.CredentialDeliveryRequested;

class VerificationDeliveryExecutionTests {

	private final ApplicationContextRunner application = new ApplicationContextRunner()
			.withInitializer(VerificationDeliveryExecutionTests::loadRuntimeConfiguration)
			.withConfiguration(AutoConfigurations.of(TaskExecutionAutoConfiguration.class,
					HttpClientAutoConfiguration.class, ImperativeHttpClientAutoConfiguration.class,
					RestClientAutoConfiguration.class))
			.withUserConfiguration(DeliveryConfiguration.class, VerificationDeliveryAsyncConfiguration.class,
					RegistrationDeliveryListener.class, CredentialDeliveryListener.class);

	@Test
	void registrationCommitReturnsBeforeASlowDeliveryCompletes() {
		application.run(context -> assertReturnsBeforeDelivery(context, registration()));
	}

	@Test
	void credentialCommitReturnsBeforeASlowDeliveryCompletes() {
		application.run(context -> assertReturnsBeforeDelivery(context,
				new CredentialDeliveryRequested(UUID.randomUUID(), "synthetic@example.test", "challenge",
						CredentialDeliveryRequested.Purpose.RESET_PASSWORD, UUID.randomUUID())));
	}

	@Test
	void deliveryExecutorIsBounded() {
		application.run(context -> {
			var executor = context.getBean("applicationTaskExecutor", ThreadPoolTaskExecutor.class);
			assertThat(executor.getMaxPoolSize()).isEqualTo(2);
			assertThat(executor.getQueueCapacity()).isEqualTo(100);
		});
	}

	@Test
	void aFullDeliveryQueueDoesNotFailTheCommittedRequest() {
		application.withPropertyValues("spring.task.execution.pool.core-size=1",
				"spring.task.execution.pool.max-size=1", "spring.task.execution.pool.queue-capacity=0")
				.run(context -> {
					var delivery = context.getBean(SlowDelivery.class);
					commit(context, registration());
					commit(context, registration());
					delivery.release.countDown();
				});
	}

	@Test
	void unresponsiveProvidersFailWithinTheConfiguredTimeout() throws IOException {
		try (var unresponsive = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
			var provider = URI.create("http://127.0.0.1:" + unresponsive.getLocalPort());
			application.run(context -> {
				var brevo = new BrevoVerificationDelivery(context.getBean(RestClient.Builder.class),
						new VerificationDeliveryProperties(provider, "test-key", "no-reply@example.test", "MentalBridge",
								URI.create("http://localhost:3000/verify-email"),
								URI.create("http://localhost:3000/reset-password")));
				var google = new GoogleTokenExchange(context.getBean(RestClient.Builder.class),
						new GoogleSignInProperties("client", "secret", provider, null));

				assertTimeoutPreemptively(Duration.ofSeconds(10),
						() -> assertThatThrownBy(() -> brevo.requestEmailVerification(UUID.randomUUID(),
								"synthetic@example.test", "challenge", UUID.randomUUID()))
								.isInstanceOf(ResourceAccessException.class));
				assertTimeoutPreemptively(Duration.ofSeconds(10),
						() -> assertThatThrownBy(() -> google.exchange("code", "verifier", "http://localhost:3000"))
								.isInstanceOf(GoogleSignInException.class));
			});
		}
	}

	private static void assertReturnsBeforeDelivery(ApplicationContext context, Object event) {
		var delivery = context.getBean(SlowDelivery.class);

		commit(context, event);

		assertThat(delivery.completed.getCount()).isEqualTo(1);
		delivery.release.countDown();
		try {
			assertThat(delivery.completed.await(5, TimeUnit.SECONDS)).isTrue();
		}
		catch (InterruptedException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private static void commit(ApplicationContext context, Object event) {
		new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
				.executeWithoutResult(status -> context.publishEvent(event));
	}

	private static RegistrationRequested registration() {
		return new RegistrationRequested(UUID.randomUUID(), "synthetic@example.test", "challenge", UUID.randomUUID());
	}

	private static void loadRuntimeConfiguration(ConfigurableApplicationContext context) {
		try {
			new YamlPropertySourceLoader()
					.load("runtime", new FileSystemResource("src/main/resources/application.yml"))
					.forEach(context.getEnvironment().getPropertySources()::addLast);
		}
		catch (IOException exception) {
			throw new IllegalStateException(exception);
		}
	}

	@Configuration(proxyBeanMethods = false)
	@EnableTransactionManagement
	static class DeliveryConfiguration {

		@Bean
		SlowDelivery slowDelivery() {
			return new SlowDelivery();
		}

		@Bean
		PlatformTransactionManager transactionManager() {
			return new AbstractPlatformTransactionManager() {
				@Override
				protected Object doGetTransaction() {
					return new Object();
				}

				@Override
				protected void doBegin(Object transaction, TransactionDefinition definition) {
				}

				@Override
				protected void doCommit(DefaultTransactionStatus status) {
				}

				@Override
				protected void doRollback(DefaultTransactionStatus status) {
				}
			};
		}
	}

	static class SlowDelivery implements VerificationDelivery {

		private final CountDownLatch release = new CountDownLatch(1);
		private final CountDownLatch completed = new CountDownLatch(1);

		@Override
		public void requestEmailVerification(UUID accountId, String normalizedEmail, String challenge,
				UUID correlationId) {
			waitForRelease();
		}

		@Override
		public void requestPasswordRecovery(UUID accountId, String normalizedEmail, String challenge,
				UUID correlationId) {
			waitForRelease();
		}

		private void waitForRelease() {
			try {
				release.await(2, TimeUnit.SECONDS);
			}
			catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
			}
			completed.countDown();
		}
	}

}
