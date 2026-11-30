package com.example.nudge.common;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.example.nudge.common.ApiException;

class RecipientTest {
    @Test
    void normalizesAndMasksEmailConsistently() {
        String recipient = Recipient.normalize("EMAIL", " Person@Example.COM ");
        assertThat(recipient).isEqualTo("person@example.com");
        assertThat(Recipient.mask("EMAIL", recipient)).isEqualTo("p***@example.com");
    }

    @Test
    void requiresInternationalSmsAndKnownChannels() {
        assertThat(Recipient.normalize("SMS", "+14155552671")).isEqualTo("+14155552671");
        assertThatThrownBy(() -> Recipient.normalize("SMS", "4155552671")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> Recipient.normalize("PUSH", "token")).isInstanceOf(ApiException.class);
    }
}
