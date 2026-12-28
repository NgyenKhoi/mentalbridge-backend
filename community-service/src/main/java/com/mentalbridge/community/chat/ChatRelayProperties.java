package com.mentalbridge.community.chat;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("mentalbridge.community.chat-relay")
public record ChatRelayProperties(@DefaultValue("PT5S") Duration interval) {
    static final String TOPIC = "mentalbridge.community.chat.v1";
    public ChatRelayProperties {
        if (interval == null
                || interval.compareTo(Duration.ofMillis(100)) < 0 || interval.compareTo(Duration.ofHours(1)) > 0) {
            throw new IllegalArgumentException("Community chat relay requires a bounded interval");
        }
    }
    Duration runLimit() { return interval.multipliedBy(9).dividedBy(10); }
}
