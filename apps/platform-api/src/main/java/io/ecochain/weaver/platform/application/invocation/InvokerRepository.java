package io.ecochain.weaver.platform.application.invocation;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * 调用方身份、凭证哈希与 Deployment 绑定的存储。不得读写明文密钥。
 */
public interface InvokerRepository {
    /**
     * 插入调用方身份行。
     *
     * @param id        调用方 ID
     * @param subject   公开主体
     * @param createdAt 创建时间
     */
    void insertInvoker(UUID id, String subject, Instant createdAt);

    /**
     * 插入凭证哈希。同一哈希冲突视为编程错误。
     *
     * @param id         凭证行 ID
     * @param invokerId  调用方 ID
     * @param secretHash SHA-256 小写十六进制
     * @param createdAt  创建时间
     */
    void insertCredential(UUID id, UUID invokerId, String secretHash, Instant createdAt);

    /**
     * 绑定 Deployment。相同主键重放返回 false。
     *
     * @param invokerId    调用方
     * @param deploymentId Deployment
     * @param createdAt    绑定时间
     * @return 是否新插入
     */
    boolean insertBinding(UUID invokerId, UUID deploymentId, Instant createdAt);

    /**
     * @param id 调用方 ID
     * @return 调用方；缺失 empty
     */
    Optional<Invoker> find(UUID id);

    /**
     * 用哈希查找调用方。
     *
     * @param secretHash SHA-256 小写十六进制
     * @return 调用方；未知 empty
     */
    Optional<Invoker> findBySecretHash(String secretHash);

    /**
     * @param invokerId    调用方
     * @param deploymentId Deployment
     * @return 是否已绑定
     */
    boolean isBound(UUID invokerId, UUID deploymentId);
}
