package io.ecochain.weaver.platform.application.invocation;

/**
 * 调用方公开主体校验。与密钥无关。
 */
public final class InvokerSubjects {
    private InvokerSubjects() {
    }

    /**
     * 校验调用方 subject。
     *
     * @param subject 公开主体；不可空
     * @return 原值
     */
    public static String requireValid(String subject) {
        if (subject == null || subject.isBlank() || subject.length() > 128
                || subject.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("invoker subject is not a bounded printable name");
        }
        return subject;
    }
}
