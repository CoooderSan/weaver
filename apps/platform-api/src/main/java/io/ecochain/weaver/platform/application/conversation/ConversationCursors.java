package io.ecochain.weaver.platform.application.conversation;

/**
 * 会话事件不透明游标 {@code <turnSeq>:<runCursor>} 的编解码；非法值一律 INVALID_REQUEST
 */
public final class ConversationCursors {
    private ConversationCursors() {
    }

    /**
     * 解析 query / Last-Event-ID 上的会话游标
     *
     * @param afterCursor 可空；空白表示从头（seq=0, cursor=-1）
     * @return [turnSeq, runCursor]
     */
    public static long[] parse(String afterCursor) {
        if (afterCursor == null || afterCursor.isBlank()) {
            return new long[]{0, -1};
        }
        String[] parts = afterCursor.split(":", -1);
        if (parts.length != 2) {
            throw new ConversationException(ConversationException.Kind.INVALID_REQUEST);
        }
        try {
            long seq = Long.parseLong(parts[0]);
            long cursor = Long.parseLong(parts[1]);
            if (seq < 0 || cursor < -1) {
                throw new ConversationException(ConversationException.Kind.INVALID_REQUEST);
            }
            return new long[]{seq, cursor};
        } catch (NumberFormatException failure) {
            throw new ConversationException(ConversationException.Kind.INVALID_REQUEST);
        }
    }

    /**
     * 把位置编码成调用方应原样回传的游标
     *
     * @param turnSeq 轮次序号，≥1
     * @param cursor  该轮 Run 事件 cursor
     * @return {@code turnSeq:cursor}
     */
    public static String format(long turnSeq, long cursor) {
        return turnSeq + ":" + cursor;
    }
}
