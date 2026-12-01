package io.ecochain.weaver.platform.application.invocation;

import java.util.regex.Pattern;

/** Instance-wide, bind-once identity. Never a credential or mutable service alias. */
public final class InvocationKey {
    private static final Pattern GRAMMAR = Pattern.compile("[a-z][a-z0-9-]{2,63}");
    private InvocationKey() {}

    public static String requireValid(String value) {
        if (value == null || !GRAMMAR.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid invocation key");
        }
        return value;
    }
}
