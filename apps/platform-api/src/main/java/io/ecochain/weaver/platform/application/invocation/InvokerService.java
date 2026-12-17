package io.ecochain.weaver.platform.application.invocation;

import io.ecochain.weaver.platform.application.ResourceNotFoundException;
import io.ecochain.weaver.platform.domain.model.InvokerRunHistory;
import io.ecochain.weaver.platform.application.security.Authorizer;
import io.ecochain.weaver.platform.application.security.IdentityProvider;
import io.ecochain.weaver.platform.domain.repository.AuditRepository;
import io.ecochain.weaver.platform.domain.repository.PlatformReadRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 开通调用方、签发哈希存储的凭证、绑定 Deployment。明文密钥只在签发响应出现一次。
 */
@Service
public class InvokerService {
    static final String SECRET_PREFIX = "wvk_";
    private static final int SECRET_BYTES = 32;

    private final InvokerRepository invokers;
    private final PlatformReadRepository platform;
    private final Authorizer authorizer;
    private final IdentityProvider identities;
    private final AuditRepository audits;
    private final Clock clock;
    private final Supplier<UUID> ids;
    private final ObjectMapper json;
    private final SecureRandom random = new SecureRandom();

    /**
     * @param invokers   存储；不可空
     * @param platform   Deployment 存在性；不可空
     * @param authorizer 操作鉴权；不可空
     * @param identities 当前主体；不可空
     * @param audits     审计；不可空
     * @param clock      时钟；不可空
     * @param ids        ID 工厂；不可空
     * @param json       审计 JSON；不可空
     */
    public InvokerService(InvokerRepository invokers, PlatformReadRepository platform,
            Authorizer authorizer, IdentityProvider identities, AuditRepository audits,
            Clock clock, Supplier<UUID> ids, ObjectMapper json) {
        this.invokers = invokers;
        this.platform = platform;
        this.authorizer = authorizer;
        this.identities = identities;
        this.audits = audits;
        this.clock = clock;
        this.ids = ids;
        this.json = json;
    }

    /**
     * 开通调用方身份。
     *
     * @param subject 公开主体；不可空
     * @return 新建的调用方
     */
    @Transactional
    public Invoker create(String subject) {
        authorizer.require("create", "invoker", "new");
        InvokerSubjects.requireValid(subject);
        Instant now = Instant.now(clock);
        UUID id = ids.get();
        invokers.insertInvoker(id, subject, now);
        Invoker created = new Invoker(id, subject, now, List.of(), null, false, false);
        audits.append(ids.get(), actor(), "invoker.created", "invoker", id.toString(),
                details("subject", subject), now);
        return created;
    }

    /**
     * 仅在没有有效凭证时签发。已有有效凭证时返回冲突，客户端须使用重新生成。
     * 响应含明文 secret，库中存 SHA-256 和显示用末四位。审计只记 credentialId。
     *
     * @param invokerId 调用方
     * @return 一次性明文凭证
     */
    @Transactional
    public IssuedInvokerCredential issue(UUID invokerId) {
        authorizer.require("create", "invoker-credential", invokerId.toString());
        requireInvoker(invokerId);
        invokers.lock(invokerId);
        requireInvoker(invokerId);
        if (invokers.hasActiveCredential(invokerId)) {
            throw new InvokerAccessException(HttpStatus.CONFLICT, "An active credential already exists. Rotate it to issue a replacement.");
        }
        return insertCredential(requireInvoker(invokerId), "invoker.credential-issued");
    }

    /**
     * 重新生成：作废该 Key 上每一把仍有效的凭证，再签发一把新的。
     * 绑定和别名不变。同一时刻只留一把有效凭证。明文只出现在返回值里。
     *
     * @param invokerId 调用方
     * @return 一次性明文新凭证
     */
    @Transactional
    public IssuedInvokerCredential rotate(UUID invokerId) {
        authorizer.require("rotate", "invoker-credential", invokerId.toString());
        requireInvoker(invokerId);
        invokers.lock(invokerId);
        if (requireInvoker(invokerId).disabled()) {
            throw new InvokerAccessException(HttpStatus.CONFLICT,
                    "Enable the key before regenerating its credential.", "invoker-disabled");
        }
        Instant now = Instant.now(clock);
        invokers.revokeActiveCredentials(invokerId, now);
        return insertCredential(requireInvoker(invokerId), "invoker.credential-rotated");
    }

    /**
     * 按创建时间新到旧列出调用方。不含密钥。
     *
     * @return 列表
     */
    public List<InvokerSummary> list() {
        authorizer.require("read", "invoker", "list");
        return invokers.list();
    }

    /**
     * 修改别名。规则与创建相同。不轮换凭证，不改绑定。
     *
     * @param invokerId 调用方
     * @param subject   新别名
     * @return 更新后的调用方
     */
    @Transactional
    public Invoker rename(UUID invokerId, String subject) {
        authorizer.require("update", "invoker", invokerId.toString());
        InvokerSubjects.requireValid(subject);
        requireInvoker(invokerId);
        invokers.lock(invokerId);
        requireInvoker(invokerId);
        Instant now = Instant.now(clock);
        if (!invokers.updateSubject(invokerId, subject)) {
            throw new ResourceNotFoundException("invoker");
        }
        audits.append(ids.get(), actor(), "invoker.renamed", "invoker", invokerId.toString(),
                details("subject", subject), now);
        return requireInvoker(invokerId);
    }

    /**
     * 拿掉一条 Deployment 开通。不取消已创建的 Run。
     *
     * @param invokerId    调用方
     * @param deploymentId Deployment
     * @return 更新后的调用方
     */
    @Transactional
    public Invoker unbind(UUID invokerId, UUID deploymentId) {
        authorizer.require("update", "invoker", invokerId.toString());
        requireInvoker(invokerId);
        invokers.lock(invokerId);
        requireInvoker(invokerId);
        platform.findDeployment(deploymentId).orElseThrow(() -> new ResourceNotFoundException("deployment"));
        Instant now = Instant.now(clock);
        if (!invokers.deleteBinding(invokerId, deploymentId)) {
            throw new ResourceNotFoundException("invoker deployment binding");
        }
        audits.append(ids.get(), actor(), "invoker.deployment-unbound", "invoker", invokerId.toString(),
                details("deploymentId", deploymentId.toString()), now);
        return requireInvoker(invokerId);
    }

    /**
     * 把调用方绑定到 Deployment。相同主键重放 200。
     *
     * @param invokerId    调用方
     * @param deploymentId Deployment
     * @return 绑定结果；created 表示首次插入
     */
    @Transactional
    public Binding bind(UUID invokerId, UUID deploymentId) {
        authorizer.require("update", "invoker", invokerId.toString());
        requireInvoker(invokerId);
        invokers.lock(invokerId);
        requireInvoker(invokerId);
        platform.findDeployment(deploymentId).orElseThrow(() -> new ResourceNotFoundException("deployment"));
        Instant now = Instant.now(clock);
        boolean created = invokers.insertBinding(invokerId, deploymentId, now);
        if (created) {
            audits.append(ids.get(), actor(), "invoker.deployment-bound", "invoker", invokerId.toString(),
                    details("deploymentId", deploymentId.toString()), now);
        }
        return new Binding(requireInvoker(invokerId), deploymentId, created);
    }

    /**
     * @param invokerId 调用方
     * @return 含绑定列表的身份
     */
    public Invoker get(UUID invokerId) {
        authorizer.require("read", "invoker", invokerId.toString());
        return requireInvoker(invokerId);
    }

    /**
     * 这把 Key 发起的调用，新到旧。不含密钥。不存在的 Key 是 404。
     *
     * @param invokerId 调用方
     * @return 历史
     */
    public List<InvokerRunHistory> listRuns(UUID invokerId) {
        authorizer.require("read", "invoker", invokerId.toString());
        requireInvoker(invokerId);
        return platform.listInvokerRuns(invokerId);
    }

    /**
     * 禁用调用方。不作废凭证哈希，不取消已创建的 Run。已禁用时保持原状态。
     *
     * @param invokerId 调用方
     * @return 禁用后的调用方
     */
    @Transactional
    public Invoker disable(UUID invokerId) {
        authorizer.require("update", "invoker", invokerId.toString());
        requireInvoker(invokerId);
        invokers.lock(invokerId);
        requireInvoker(invokerId);
        Instant now = Instant.now(clock);
        if (invokers.disable(invokerId, now)) {
            audits.append(ids.get(), actor(), "invoker.disabled", "invoker", invokerId.toString(),
                    details("status", "disabled"), now);
        }
        return requireInvoker(invokerId);
    }

    /**
     * 重新启用。接受禁用前的同一把凭证，不重新签发。
     *
     * @param invokerId 调用方
     * @return 启用后的调用方
     */
    @Transactional
    public Invoker enable(UUID invokerId) {
        authorizer.require("update", "invoker", invokerId.toString());
        requireInvoker(invokerId);
        invokers.lock(invokerId);
        requireInvoker(invokerId);
        Instant now = Instant.now(clock);
        if (invokers.enable(invokerId)) {
            audits.append(ids.get(), actor(), "invoker.enabled", "invoker", invokerId.toString(),
                    details("status", "enabled"), now);
        }
        return requireInvoker(invokerId);
    }

    /**
     * 软删除。作废当前凭证并移除全部开通。不取消已创建的 Run，身份行保留给调用方证据。
     *
     * @param invokerId 调用方
     */
    @Transactional
    public void delete(UUID invokerId) {
        authorizer.require("delete", "invoker", invokerId.toString());
        requireInvoker(invokerId);
        invokers.lock(invokerId);
        requireInvoker(invokerId);
        Instant now = Instant.now(clock);
        invokers.revokeActiveCredentials(invokerId, now);
        invokers.deleteBindings(invokerId);
        if (!invokers.markDeleted(invokerId, now)) {
            throw new ResourceNotFoundException("invoker");
        }
        audits.append(ids.get(), actor(), "invoker.deleted", "invoker", invokerId.toString(),
                details("status", "deleted"), now);
    }

    /**
     * 用明文密钥解析仍有效的调用方。未知、作废或格式非法一律 401，响应不区分哈希是否存在。
     * 禁用与删除由调用门禁另行判断：禁用不在这里作废哈希。
     *
     * @param secret 请求携带的凭证，可空
     * @return 调用方
     */
    public Invoker authenticate(String secret) {
        if (!plausibleSecret(secret)) {
            throw new InvokerAccessException(HttpStatus.UNAUTHORIZED, "invoker credential required");
        }
        return invokers.findBySecretHash(sha256(secret))
                .orElseThrow(() -> new InvokerAccessException(HttpStatus.UNAUTHORIZED, "invoker credential required"));
    }

    /**
     * 识别这把密钥曾经属于哪把 Key，包括已作废的凭证。不能用来放行。
     * 从未签发过的密钥返回 empty，这样无效密钥的 HTTP 响应仍然不暴露哈希是否存在。
     *
     * @param secret 请求携带的凭证；可空
     * @return 已知调用方；未知或格式非法时 empty
     */
    public Optional<Invoker> identify(String secret) {
        if (!plausibleSecret(secret)) {
            return Optional.empty();
        }
        return invokers.findBySecretHashAny(sha256(secret));
    }

    private static boolean plausibleSecret(String secret) {
        return secret != null && secret.startsWith(SECRET_PREFIX) && secret.length() == SECRET_PREFIX.length() + 64;
    }

    /**
     * 已认证调用方必须绑定目标 Deployment，否则 403。
     *
     * @param invoker      已认证调用方
     * @param deploymentId 目标 Deployment
     */
    public void requireBound(Invoker invoker, UUID deploymentId) {
        if (!invokers.isBound(invoker.id(), deploymentId)) {
            throw new InvokerAccessException(HttpStatus.FORBIDDEN, "invoker is not bound to this deployment");
        }
    }

    /**
     * @param invokerId    调用方
     * @param deploymentId Deployment
     * @return 是否绑定
     */
    public boolean isBound(UUID invokerId, UUID deploymentId) {
        return invokers.isBound(invokerId, deploymentId);
    }

    /**
     * 写入新哈希和末四位并返回明文。调用方已持有事务和行锁。审计只记 credentialId。
     *
     * @param invoker 当前调用方
     * @param action  审计动作
     * @return 一次性明文凭证
     */
    private IssuedInvokerCredential insertCredential(Invoker invoker, String action) {
        String secret = SECRET_PREFIX + HexFormat.of().formatHex(randomBytes());
        Instant now = Instant.now(clock);
        UUID credentialId = ids.get();
        invokers.insertCredential(credentialId, invoker.id(), sha256(secret), secret.substring(secret.length() - 4), now);
        audits.append(ids.get(), actor(), action, "invoker", invoker.id().toString(),
                details("credentialId", credentialId.toString()), now);
        return new IssuedInvokerCredential(credentialId, invoker, secret);
    }

    private Invoker requireInvoker(UUID id) {
        return invokers.find(id).orElseThrow(() -> new ResourceNotFoundException("invoker"));
    }

    private String actor() {
        return identities.currentIdentity().subject();
    }

    private byte[] randomBytes() {
        byte[] bytes = new byte[SECRET_BYTES];
        random.nextBytes(bytes);
        return bytes;
    }

    /**
     * 非密审计 JSON。不得写入密钥。
     *
     * @param field 字段名
     * @param value 字段值
     * @return JSON 对象文本
     */
    private String details(String field, String value) {
        ObjectNode node = json.createObjectNode();
        node.put(field, value);
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("failed to serialize invoker audit details", failure);
        }
    }

    /**
     * SHA-256 小写十六进制。只用于存储与查找，不回写事件。
     *
     * @param secret 明文密钥
     * @return 64 位 hex
     */
    static String sha256(String secret) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    /**
     * 绑定结果。
     *
     * @param invoker      调用方（含最新绑定列表）
     * @param deploymentId 本次目标
     * @param created      是否首次插入
     */
    public record Binding(Invoker invoker, UUID deploymentId, boolean created) {
    }
}
