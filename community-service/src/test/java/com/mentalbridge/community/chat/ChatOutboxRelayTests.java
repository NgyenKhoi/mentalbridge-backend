package com.mentalbridge.community.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;

class ChatOutboxRelayTests {
    private final ChatRelayPersistence persistence = mock(ChatRelayPersistence.class);
    private final ChatKafkaSink sink = mock(ChatKafkaSink.class);
    private final Clock clock = mock(Clock.class);
    private Instant now = Instant.parse("2026-12-28T10:00:00Z");

    ChatOutboxRelayTests() { when(clock.instant()).thenAnswer(call -> now); }

    @Test
    void oneRunDrainsMoreFactsThanOneGroupSenderProducesBetweenRuns() throws Exception {
        due(180);
        new ChatOutboxRelay(persistence, sink, new ChatRelayProperties(Duration.ofSeconds(5)), clock).publishDue();
        verify(sink, times(180)).publish(any());
        verify(persistence, times(180)).published(any());
    }

    @Test
    void aRunStopsClaimingBeforeTheNextIntervalWouldStart() throws Exception {
        due(180);
        doAnswer(call -> { now = now.plusSeconds(1); return null; }).when(sink).publish(any());
        var started = now;
        new ChatOutboxRelay(persistence, sink, new ChatRelayProperties(Duration.ofSeconds(4)), clock).publishDue();
        assertThat(Duration.between(started, now)).isEqualTo(Duration.ofSeconds(4));
        verify(persistence, times(4)).claim();
        verify(persistence, times(4)).published(any());
    }

    private void due(int count) {
        var remaining = new AtomicInteger(count);
        when(persistence.claim()).thenAnswer(call -> remaining.getAndDecrement() > 0
                ? Optional.of(new ChatRelayPersistence.PendingFact(UUID.randomUUID(), UUID.randomUUID(), JsonNodeFactory.instance.objectNode(), 1))
                : Optional.empty());
    }
}
