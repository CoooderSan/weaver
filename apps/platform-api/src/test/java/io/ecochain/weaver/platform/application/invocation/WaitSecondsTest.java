package io.ecochain.weaver.platform.application.invocation;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** waitSeconds 边界：0 立即返回，1–30 可等，越界拒绝 */
class WaitSecondsTest {
    /** 0 立即返回，30 是允许的上限 */
    @Test
    void zeroIsImmediateAndUpperBoundIsThirtySeconds() {
        WaitSeconds zero = WaitSeconds.of(0);
        assertThat(zero.isImmediate()).isTrue();
        assertThat(zero.timeoutMillis()).isZero();
        WaitSeconds max = WaitSeconds.of(30);
        assertThat(max.isImmediate()).isFalse();
        assertThat(max.timeoutMillis()).isEqualTo(30_000L);
    }

    /** 越界必须拒绝，不能截断成 0 或 30 */
    @Test
    void rejectsNegativeAndAboveThirty() {
        assertThatThrownBy(() -> WaitSeconds.of(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WaitSeconds.of(31)).isInstanceOf(IllegalArgumentException.class);
    }
}
