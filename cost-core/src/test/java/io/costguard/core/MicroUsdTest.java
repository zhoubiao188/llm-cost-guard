package io.costguard.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MicroUsdTest {

    @Test
    void parsesAndFormatsUsdValues() {
        assertThat(MicroUsd.parse("1.25")).isEqualTo(1_250_000);
        assertThat(MicroUsd.parse("0.000001")).isEqualTo(1);
        assertThat(MicroUsd.format(1_250_000)).isEqualTo("$1.25");
        assertThat(MicroUsd.format(1)).isEqualTo("$0.000001");
        assertThat(MicroUsd.format(7_500)).isEqualTo("$0.0075");
    }
}
