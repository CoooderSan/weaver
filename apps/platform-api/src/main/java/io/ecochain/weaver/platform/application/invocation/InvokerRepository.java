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
     * 插入凭证哈希和显示用末四位。同一哈希冲突视为编程错误。
     *
     * @param id         凭证行 ID
     * @param invokerId  调用方 ID
     * @param secretHash SHA-256 小写十六进制
     * @param secretLast4 显示用末四位
     * @param createdAt  创建时间
     */
    void insertCredential(UUID id, UUID invokerId, String secretHash, String secretLast4, Instant createdAt);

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
     * 锁住调用方行，使轮换与首次签发串行。
     *
     * @param id 调用方 ID
     */
    void lock(UUID id);

    /** @return 是否已有有效凭证，包括没有掩码提示的旧凭证 */
    boolean hasActiveCredential(UUID invokerId);

    /**
     * 修改公开别名。不触碰凭证或绑定。
     *
     * @param id      调用方 ID
     * @param subject 新别名
     * @return 是否更新到一行
     */
    boolean updateSubject(UUID id, String subject);

    /**
     * 把仍有效的凭证哈希标成作废。不改哈希，不删行，不写明文。
     *
     * @param invokerId 调用方
     * @param revokedAt 作废时间
     * @return 作废行数
     */
    int revokeActiveCredentials(UUID invokerId, Instant revokedAt);

    /**
     * 删除一条开通。不存在则 false。
     *
     * @param invokerId    调用方
     * @param deploymentId Deployment
     * @return 是否删掉一行
     */
    boolean deleteBinding(UUID invokerId, UUID deploymentId);

    /**
     * 按创建时间新到旧列出调用方。一次查出绑定，不含密钥。
     *
     * @return 列表；可空
     */
    java.util.List<InvokerSummary> list();

    /**
     * @param id 调用方 ID
     * @return 调用方；缺失 empty
     */
    Optional<Invoker> find(UUID id);

    /**
     * 用仍有效的哈希查找调用方。已作废的哈希不认证。
     *
     * @param secretHash SHA-256 小写十六进制
     * @return 调用方；未知或已作废时 empty
     */
    Optional<Invoker> findBySecretHash(String secretHash);

    /**
     * 用哈希查找调用方，包含已作废的凭证。只用于把 401 记到这把 Key 的历史上，不能用于认证。
     *
     * @param secretHash SHA-256 小写十六进制
     * @return 调用方；从未签发过该哈希时 empty
     */
    Optional<Invoker> findBySecretHashAny(String secretHash);

    /**
     * @param invokerId    调用方
     * @param deploymentId Deployment
     * @return 是否已绑定
     */
    boolean isBound(UUID invokerId, UUID deploymentId);
}
