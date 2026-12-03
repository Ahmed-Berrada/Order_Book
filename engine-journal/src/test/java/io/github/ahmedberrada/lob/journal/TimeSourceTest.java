package io.github.ahmedberrada.lob.journal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.Rulebook;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TimeSourceTest {

    @Test
    @Rulebook({"RS-006", "TT-006"})
    void theMonotonicClockHoldsItsHighestReadingWhileTheSourceStepsBack() {
        AtomicLong source = new AtomicLong(1_000);
        TimeSource clock = TimeSource.monotonic(source::get);

        assertThat(clock.nowMicros()).isEqualTo(1_000);
        source.set(500);                                       // an NTP step back
        assertThat(clock.nowMicros()).isEqualTo(1_000);
        source.set(1_001);                                     // caught up: follows the source again
        assertThat(clock.nowMicros()).isEqualTo(1_001);
    }
}
