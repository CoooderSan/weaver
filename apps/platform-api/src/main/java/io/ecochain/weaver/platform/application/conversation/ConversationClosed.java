package io.ecochain.weaver.platform.application.conversation;

import java.util.UUID;

/**
 * 会话已持久化为 CLOSED，提交后结束该会话上的 SSE
 *
 * @param conversationId 刚刚关闭的会话
 */
public record ConversationClosed(UUID conversationId) {
}
