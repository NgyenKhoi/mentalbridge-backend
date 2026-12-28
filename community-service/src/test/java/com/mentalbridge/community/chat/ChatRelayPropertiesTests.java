package com.mentalbridge.community.chat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class ChatRelayPropertiesTests {
    @Test
    void rejectsUnboundedScheduling() {
        assertThatThrownBy(() -> new ChatRelayProperties(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChatRelayProperties(Duration.ofHours(2))).isInstanceOf(IllegalArgumentException.class);
    }
}
