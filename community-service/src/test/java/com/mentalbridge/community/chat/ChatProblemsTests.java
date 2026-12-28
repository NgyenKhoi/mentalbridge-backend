package com.mentalbridge.community.chat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockHttpServletRequest;

@ExtendWith(OutputCaptureExtension.class)
class ChatProblemsTests {
    @Test
    void aDatabaseFailureIsReportedWithTheResponseCorrelationAndWithoutItsMessage(CapturedOutput output) {
        var response = new ChatProblems().persistence(new DataIntegrityViolationException("private row detail"), new MockHttpServletRequest());
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).containsEntry("code", "DEPENDENCY_UNAVAILABLE");
        assertThat(output).contains("code=CHAT_PERSISTENCE_UNAVAILABLE exception=DataIntegrityViolationException correlationId="
                + response.getBody().get("correlationId")).doesNotContain("private row detail");
    }
}
