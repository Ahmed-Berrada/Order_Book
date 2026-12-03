package io.github.ahmedberrada.lob.marketdata.transparency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.marketdata.transparency.LargeInScale.Tier;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class LargeInScaleTest {

    private static final LargeInScale BAND = LargeInScale.parse("400000:MINUTES_60, 800000:MINUTES_120,1500000:END_OF_DAY");

    private static BigDecimal value(String value) {
        return new BigDecimal(value);
    }

    @Test
    @Rulebook("TT-004")
    void aTradeReachesAThresholdFromItsExactValue() {
        assertThat(BAND.deferral(value("399999.99"))).isEmpty();
        assertThat(BAND.deferral(value("400000.00"))).contains(Deferral.MINUTES_60);
        assertThat(BAND.deferral(value("799999.99"))).contains(Deferral.MINUTES_60);
        assertThat(BAND.deferral(value("800000"))).contains(Deferral.MINUTES_120);
        assertThat(BAND.deferral(value("1499999.999"))).contains(Deferral.MINUTES_120);
        assertThat(BAND.deferral(value("1500000.0"))).contains(Deferral.END_OF_DAY);
        assertThat(BAND.deferral(value("99000000"))).contains(Deferral.END_OF_DAY);
        assertThat(LargeInScale.NONE.deferral(value("99000000"))).isEmpty();
    }

    @Test
    @Rulebook("TT-010")
    void thresholdsAndDeferralsMustIncreaseTogether() {
        assertThatIllegalArgumentException().isThrownBy(() -> LargeInScale.parse("400000:MINUTES_60,400000:MINUTES_120"))
                .withMessageContaining("must increase");
        assertThatIllegalArgumentException().isThrownBy(() -> LargeInScale.parse("400000:MINUTES_120,800000:MINUTES_60"))
                .withMessageContaining("defer longer");
        assertThatIllegalArgumentException().isThrownBy(() -> LargeInScale.parse("400000:MINUTES_60,800000:MINUTES_60"))
                .withMessageContaining("defer longer");
        assertThatIllegalArgumentException().isThrownBy(() -> new Tier(BigDecimal.ZERO, Deferral.MINUTES_60))
                .withMessageContaining("positive");
        assertThatIllegalArgumentException().isThrownBy(() -> LargeInScale.parse("400000"))
                .withMessageContaining("<minimum>:<deferral>");
        assertThatIllegalArgumentException().isThrownBy(() -> LargeInScale.parse("4e:MINUTES_60"))
                .withMessageContaining("not a large-in-scale threshold");
        assertThatIllegalArgumentException().isThrownBy(() -> LargeInScale.parse("400000:HOURS_3"));
        assertThat(new LargeInScale(List.of(new Tier(BigDecimal.TEN, Deferral.END_OF_DAY))).tiers()).hasSize(1);
    }
}
