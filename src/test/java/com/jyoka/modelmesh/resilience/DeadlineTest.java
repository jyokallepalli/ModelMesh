package com.jyoka.modelmesh.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jyoka.modelmesh.provider.DeadlineExceededException;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import org.junit.jupiter.api.Test;

class DeadlineTest {

    @Test
    void noneNeverExpires() {
        assertThat(Deadline.NONE.isNone()).isTrue();
        assertThat(Deadline.NONE.expired()).isFalse();
        assertThat(Deadline.NONE.remainingMs()).isEqualTo(Long.MAX_VALUE);
        Deadline.NONE.check("anywhere");
    }

    @Test
    void aDeadlineCountsDownAndThenExpires() throws Exception {
        Deadline deadline = Deadline.after(60);

        assertThat(deadline.isNone()).isFalse();
        assertThat(deadline.expired()).isFalse();
        assertThat(deadline.remainingMs()).isBetween(1L, 60L);
        Thread.sleep(80);
        assertThat(deadline.expired()).isTrue();
        assertThat(deadline.remainingMs()).isZero();
    }

    @Test
    void checkThrowsADeadlineExceptionThatSaysHowLongAndWhere() throws Exception {
        Deadline deadline = Deadline.after(10);
        Thread.sleep(25);

        assertThatThrownBy(() -> deadline.check("before trying mock-a"))
                .isInstanceOf(DeadlineExceededException.class)
                .hasMessageContaining("10 ms")
                .hasMessageContaining("before trying mock-a");
    }

    @Test
    void aDeadlineExceptionIsATimeoutSoItIsAGatewayTimeoutToClients() {
        assertThat(Deadline.after(1).exceeded("x")).isInstanceOf(ProviderTimeoutException.class);
    }
}
