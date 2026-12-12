package io.ecochain.weaver.platform.application.invocation;

import java.util.UUID;

/**
 * 新签发的调用方凭证。secret 只在这一次响应里出现，之后只存哈希。
 *
 * @param credentialId 凭证行 ID
 * @param invoker      所属调用方
 * @param secret       明文密钥；调用方必须保存，平台不再返回
 */
public record IssuedInvokerCredential(UUID credentialId, Invoker invoker, String secret) {
}
