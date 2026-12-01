package io.ecochain.weaver.platform.application.invocation;

/**
 * by-key 创建 Run 时的同步等待时长
 *
 * @param seconds 等待秒数；0 表示立即返回，1–30 表示最多等待这么久
 */
public record WaitSeconds(int seconds) {
    /** 产品约定的等待上限，超过则视为非法请求而不是无限等 */
    private static final int MAX_SECONDS = 30;

    public WaitSeconds {
        // 校验放在构造器，避免绕过 of() 直接 new 出非法值
        if (seconds < 0 || seconds > MAX_SECONDS) {
            throw new IllegalArgumentException("waitSeconds must be between 0 and 30");
        }
    }

    /**
     * 解析查询参数
     *
     * @param seconds 调用方传入的秒数，可为 0；不可为负或超过上限
     * @return 合法等待值
     * @throws IllegalArgumentException 超出 [0, 30]
     */
    public static WaitSeconds of(int seconds) {
        return new WaitSeconds(seconds);
    }

    /**
     * 是否走原来的立即返回路径
     *
     * @return 0 秒时为 true
     */
    public boolean isImmediate() {
        return seconds == 0;
    }

    /**
     * DeferredResult 超时毫秒数
     *
     * @return 秒数换算的毫秒；立即返回路径不会用到
     */
    public long timeoutMillis() {
        return seconds * 1000L;
    }
}
