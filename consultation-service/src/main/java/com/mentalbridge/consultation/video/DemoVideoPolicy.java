package com.mentalbridge.consultation.video;

import java.time.Clock;
import java.util.UUID;

import jakarta.annotation.PostConstruct;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;

import com.mentalbridge.consultation.entitlement.EntitlementSource;

@Service
public class DemoVideoPolicy {

	private final LiveKitProperties properties;
	private final Environment environment;
	private final DemoVideoAccessRepository access;
	private final Clock clock;

	DemoVideoPolicy(LiveKitProperties properties, Environment environment, DemoVideoAccessRepository access,
			Clock clock) {
		this.properties = properties;
		this.environment = environment;
		this.access = access;
		this.clock = clock;
	}

	@PostConstruct
	void validateEnvironment() {
		if (properties.isDemoImmediateAccessEnabled() && !developmentProfile()) {
			throw new IllegalStateException("Immediate demo video requires an explicit local, dev or test profile; staging/production is prohibited");
		}
	}

	public boolean allowsSource(EntitlementSource source) {
		return properties.isDemoImmediateAccessEnabled() && developmentProfile() && source == EntitlementSource.DEMO;
	}

	public boolean allowsUser(UUID userId) {
		if (userId == null || !allowsSource(EntitlementSource.DEMO)) return false;
		return access.hasCurrentDemoEntitlement(userId, clock.instant());
	}

	public boolean allowsCredit(UUID userId, UUID creditId) {
		if (!allowsUser(userId)) return false;
		return access.hasHeldDemoCredit(userId, creditId, clock.instant());
	}

	private boolean developmentProfile() {
		return environment.acceptsProfiles(Profiles.of("local", "dev", "test"))
				&& !environment.acceptsProfiles(Profiles.of("prod", "production", "staging"));
	}
}
