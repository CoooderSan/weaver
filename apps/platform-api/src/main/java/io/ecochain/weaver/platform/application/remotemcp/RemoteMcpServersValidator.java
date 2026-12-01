package io.ecochain.weaver.platform.application.remotemcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deployment sibling {@code mcpServers} 与 Extension {@code remoteMcpSlots} 的 fail-closed 校验与安全投影
 * <p>
 * 不触碰 exact-4 policy；省略或空数组表示不挂 remote。正在补齐 weaver-000062 能力，非「已支持」声明
 */
@Component
public final class RemoteMcpServersValidator {
    private static final Pattern ID = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}$");
    private static final Pattern SECRET_REF = Pattern.compile("^[a-z0-9][a-z0-9._/-]{0,127}$");
    private static final Pattern HEADER_NAME = Pattern.compile("^[A-Za-z0-9-]{1,64}$");
    private static final String TRANSPORT = "streamable-http";
    private static final int MAX_SERVERS = 32;
    private static final int MAX_HEADERS = 32;
    private static final int MAX_ALLOWLIST = 128;

    private final RemoteMcpSecretResolver secrets;

    /**
     * @param secrets secretRef 可解析性门禁；不可为 null
     */
    public RemoteMcpServersValidator(RemoteMcpSecretResolver secrets) {
        this.secrets = Objects.requireNonNull(secrets, "secrets");
    }

    /**
     * 校验并规范化 mcpServers；失败抛 IllegalArgumentException（由准入层映射为 invalid-request）
     *
     * @param mcpServers 请求 sibling；null 或 missing 视为不挂 remote
     * @param slots Extension 槽位；null 视为无槽位
     * @return 规范化后的数组（可能为空）
     */
    public ArrayNode validateAndNormalize(JsonNode mcpServers, JsonNode slots) {
        ArrayNode normalized = JsonNodeFactory.instance.arrayNode();
        if (mcpServers == null || mcpServers.isNull() || mcpServers.isMissingNode()) {
            requireEmptySlotsWhenNoServers(slots);
            return normalized;
        }
        if (!mcpServers.isArray() || mcpServers.size() > MAX_SERVERS) {
            throw new IllegalArgumentException("mcpServers must be an array with at most " + MAX_SERVERS + " entries");
        }
        if (mcpServers.isEmpty()) {
            requireEmptySlotsWhenNoServers(slots);
            return normalized;
        }
        Map<String, JsonNode> slotById = indexSlots(slots);
        if (slotById.isEmpty()) {
            // 无 Extension 槽位时不允许写 remote 终值，避免绕过模板面
            throw new IllegalArgumentException("mcpServers require Extension remoteMcpSlots on the Agent Version");
        }
        Set<String> seen = new HashSet<>();
        Set<String> required = requiredSlotIds(slotById);
        for (JsonNode entry : mcpServers) {
            ObjectNode server = validateServer(entry, slotById, seen);
            normalized.add(server);
            required.remove(server.path("id").asText());
        }
        if (!required.isEmpty()) {
            throw new IllegalArgumentException("required remoteMcpSlots missing values: " + required);
        }
        return normalized;
    }

    /**
     * 校验 Extension 槽位模板
     *
     * @param slots 槽位数组；不可为 null
     * @return 规范化槽位数组
     */
    public ArrayNode validateSlots(JsonNode slots) {
        if (slots == null || !slots.isArray() || slots.size() > MAX_SERVERS) {
            throw new IllegalArgumentException("remoteMcpSlots must be an array with at most " + MAX_SERVERS + " entries");
        }
        ArrayNode normalized = JsonNodeFactory.instance.arrayNode();
        Set<String> seen = new HashSet<>();
        for (JsonNode slot : slots) {
            if (slot == null || !slot.isObject()) {
                throw new IllegalArgumentException("remoteMcpSlot must be an object");
            }
            // 仅允许模板字段，拒绝未知键
            Set<String> keys = new HashSet<>();
            slot.fieldNames().forEachRemaining(keys::add);
            if (!Set.of("id", "transport", "description", "required").containsAll(keys)) {
                throw new IllegalArgumentException("remoteMcpSlot has unknown fields");
            }
            String id = text(slot.get("id"), "remoteMcpSlot.id");
            if (!ID.matcher(id).matches() || !seen.add(id)) {
                throw new IllegalArgumentException("remoteMcpSlot.id invalid or duplicate");
            }
            if (!TRANSPORT.equals(text(slot.get("transport"), "remoteMcpSlot.transport"))) {
                throw new IllegalArgumentException("remoteMcpSlot.transport must be streamable-http");
            }
            ObjectNode out = JsonNodeFactory.instance.objectNode().put("id", id).put("transport", TRANSPORT);
            if (slot.has("description")) {
                String description = text(slot.get("description"), "remoteMcpSlot.description");
                if (description.length() > 500) {
                    throw new IllegalArgumentException("remoteMcpSlot.description too long");
                }
                out.put("description", description);
            }
            if (slot.has("required")) {
                if (!slot.get("required").isBoolean()) {
                    throw new IllegalArgumentException("remoteMcpSlot.required must be boolean");
                }
                out.put("required", slot.get("required").asBoolean());
            }
            normalized.add(out);
        }
        return normalized;
    }

    /**
     * Safe 读回投影：回显 secretRef 名与 secretConfigured；headers 仅回显名称，永不回显 header 值或 secret 明文
     *
     * @param stored 已持久化 mcpServers；可空
     * @return 投影数组（缺省为空数组）
     */
    public ArrayNode projectSafe(JsonNode stored) {
        ArrayNode out = JsonNodeFactory.instance.arrayNode();
        if (stored == null || !stored.isArray()) {
            return out;
        }
        for (JsonNode entry : stored) {
            if (entry == null || !entry.isObject()) {
                continue;
            }
            ObjectNode authIn = entry.path("auth").isObject() ? (ObjectNode) entry.get("auth") : JsonNodeFactory.instance.objectNode();
            ObjectNode authOut = JsonNodeFactory.instance.objectNode();
            if (authIn.has("mode")) {
                authOut.put("mode", authIn.path("mode").asText());
            }
            if (authIn.has("secretRef") && authIn.get("secretRef").isTextual()) {
                String ref = authIn.get("secretRef").asText();
                authOut.put("secretRef", ref);
                authOut.put("secretConfigured", secrets.isResolvable(ref));
            }
            // Product Q2：Safe 投影只回显 header 名 / headersConfigured，永不回显 header 值
            if (authIn.has("headers") && authIn.get("headers").isObject()) {
                JsonNode headers = authIn.get("headers");
                ArrayNode headerNames = JsonNodeFactory.instance.arrayNode();
                Iterator<String> names = headers.fieldNames();
                while (names.hasNext()) {
                    headerNames.add(names.next());
                }
                authOut.set("headerNames", headerNames);
                authOut.put("headersConfigured", headers.size() > 0);
            }
            ObjectNode server = JsonNodeFactory.instance.objectNode()
                    .put("id", entry.path("id").asText())
                    .put("transport", entry.path("transport").asText())
                    // 纵深防御：即使历史行带 userinfo，投影也不得回显凭据
                    .put("url", projectSafeUrl(entry.path("url").asText("")));
            server.set("auth", authOut);
            server.set("toolAllowlist", entry.path("toolAllowlist").isArray()
                    ? entry.get("toolAllowlist").deepCopy()
                    : JsonNodeFactory.instance.arrayNode());
            out.add(server);
        }
        return out;
    }

    private ObjectNode validateServer(JsonNode entry, Map<String, JsonNode> slotById, Set<String> seen) {
        if (entry == null || !entry.isObject()) {
            throw new IllegalArgumentException("mcpServers entry must be an object");
        }
        Set<String> keys = new HashSet<>();
        entry.fieldNames().forEachRemaining(keys::add);
        if (!Set.of("id", "transport", "url", "auth", "toolAllowlist").equals(keys)) {
            throw new IllegalArgumentException("mcpServers entry fields must be exactly id,transport,url,auth,toolAllowlist");
        }
        String id = text(entry.get("id"), "mcpServers.id");
        if (!ID.matcher(id).matches() || !seen.add(id)) {
            throw new IllegalArgumentException("mcpServers.id invalid or duplicate");
        }
        if (!slotById.containsKey(id)) {
            throw new IllegalArgumentException("mcpServers.id is not declared in remoteMcpSlots: " + id);
        }
        String transport = text(entry.get("transport"), "mcpServers.transport");
        if (!TRANSPORT.equals(transport)) {
            // 未知 / 非默认 transport：fail-closed
            throw new IllegalArgumentException("mcpServers.transport must be streamable-http");
        }
        String url = text(entry.get("url"), "mcpServers.url");
        if (url.length() > 2048 || url.toLowerCase(Locale.ROOT).contains("resource_id=")) {
            throw new IllegalArgumentException("mcpServers.url invalid or must not embed resource_id");
        }
        // 写路径强制：无 userinfo；拒绝 IMDS / link-local；MVP 仍允许 RFC1918 http
        requireSafeRemoteMcpUrl(url);
        ObjectNode auth = validateAuth(entry.get("auth"));
        ArrayNode allowlist = validateAllowlist(entry.get("toolAllowlist"));
        ObjectNode out = JsonNodeFactory.instance.objectNode()
                .put("id", id)
                .put("transport", TRANSPORT)
                .put("url", url);
        out.set("auth", auth);
        out.set("toolAllowlist", allowlist);
        return out;
    }

    /**
     * 校验 mcpServers.url：http(s)+host、禁止 userinfo、禁止 IMDS/link-local
     * <p>
     * 与 {@code PublicRuntimeUrls} / {@code PiRuntimeHttpTransport} 对齐拒绝 userinfo；
     * 主机判定仅解析字面量 IP，避免 DNS 旁路
     *
     * @param url 待校验 URL；不可空
     */
    static void requireSafeRemoteMcpUrl(String url) {
        final URI uri;
        try {
            uri = URI.create(url);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("mcpServers.url must be a valid URI");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        // MVP：测试内网放行 http；https 仍推荐。生产强制 https 另开 Intent。
        if ((!"https".equals(scheme) && !"http".equals(scheme)) || uri.getHost() == null) {
            throw new IllegalArgumentException("mcpServers.url must be http or https with host");
        }
        // 对齐 PublicRuntimeUrls：URL 不得携带 userinfo（user:pass@host）
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("mcpServers.url must not contain userinfo");
        }
        if (isDeniedLinkLocalOrImdsHost(uri.getHost())) {
            throw new IllegalArgumentException("mcpServers.url must not target link-local or cloud metadata addresses");
        }
    }

    /**
     * Safe 投影用 URL：剥离 userinfo，避免历史脏数据回显凭据
     *
     * @param url 已存储 URL；可空字符串
     * @return 无 userinfo 的 URL；无法解析时返回原值
     */
    static String projectSafeUrl(String url) {
        if (url == null || url.isEmpty()) {
            return url == null ? "" : url;
        }
        try {
            URI uri = URI.create(url);
            if (uri.getRawUserInfo() == null && uri.getUserInfo() == null) {
                return url;
            }
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(),
                    uri.getPath(), uri.getQuery(), uri.getFragment()).toString();
        } catch (URISyntaxException | RuntimeException ignored) {
            // 投影路径不得因脏 URL 失败；写路径已 fail-closed
            return url;
        }
    }

    /**
     * 判定主机是否为 IPv4 link-local/IMDS（169.254/16）或 IPv6 link-local / IPv4-mapped 等价形式
     * <p>
     * 仅检查字面量 IP，不解析 DNS，避免 SSRF 旁路；RFC1918 私网字面量仍放行（MVP）
     *
     * @param host URI host；可为 null
     * @return true 表示必须拒绝
     */
    static boolean isDeniedLinkLocalOrImdsHost(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        // java.net.URI.getHost() 对 IPv6 可能保留方括号，需剥除后再判定
        if (normalized.startsWith("[") && normalized.endsWith("]") && normalized.length() > 2) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        int zone = normalized.indexOf('%');
        if (zone >= 0) {
            normalized = normalized.substring(0, zone);
        }
        if (isIpv4Literal(normalized)) {
            return isLinkLocalIpv4(normalized);
        }
        if (normalized.startsWith("::ffff:")) {
            String mapped = normalized.substring("::ffff:".length());
            if (isIpv4Literal(mapped)) {
                return isLinkLocalIpv4(mapped);
            }
            // ::ffff:a9fe:xxxx 十六进制 IPv4-mapped（a9fe = 169.254）
            return isLinkLocalIpv4MappedHex(mapped);
        }
        if (normalized.contains(":")) {
            return isIpv6LinkLocal(normalized);
        }
        return false;
    }

    /**
     * @param host 候选主机串
     * @return 是否为点分 IPv4 字面量
     */
    private static boolean isIpv4Literal(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            int value = 0;
            for (int i = 0; i < part.length(); i++) {
                char ch = part.charAt(i);
                if (ch < '0' || ch > '9') {
                    return false;
                }
                value = value * 10 + (ch - '0');
            }
            if (value > 255) {
                return false;
            }
        }
        return true;
    }

    /**
     * @param ipv4 点分 IPv4
     * @return 是否落在 169.254.0.0/16
     */
    private static boolean isLinkLocalIpv4(String ipv4) {
        String[] parts = ipv4.split("\\.", -1);
        return "169".equals(parts[0]) && "254".equals(parts[1]);
    }

    /**
     * @param mappedHex {@code ::ffff:} 后的 {@code a9fe:xxxx} 形式
     * @return 是否映射到 169.254/16
     */
    private static boolean isLinkLocalIpv4MappedHex(String mappedHex) {
        String[] hextets = mappedHex.split(":", -1);
        if (hextets.length != 2) {
            return false;
        }
        try {
            int high = Integer.parseInt(hextets[0], 16);
            Integer.parseInt(hextets[1], 16);
            return high == 0xa9fe;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    /**
     * @param host IPv6 字面量（无方括号）
     * @return 是否为 fe80::/10 link-local
     */
    private static boolean isIpv6LinkLocal(String host) {
        int colon = host.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        String first = host.substring(0, colon);
        try {
            int hextet = Integer.parseInt(first, 16);
            // fe80::/10 ⇒ (hextet & 0xffc0) == 0xfe80
            return (hextet & 0xffc0) == 0xfe80;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private ObjectNode validateAuth(JsonNode auth) {
        if (auth == null || !auth.isObject()) {
            throw new IllegalArgumentException("mcpServers.auth is required");
        }
        Set<String> keys = new HashSet<>();
        auth.fieldNames().forEachRemaining(keys::add);
        if (!Set.of("mode", "secretRef", "headers").containsAll(keys)) {
            throw new IllegalArgumentException("mcpServers.auth has unknown fields");
        }
        boolean modeNone = auth.has("mode");
        if (modeNone) {
            if (!"none".equals(text(auth.get("mode"), "mcpServers.auth.mode"))) {
                throw new IllegalArgumentException("mcpServers.auth.mode only supports none");
            }
            if (auth.has("secretRef") || auth.has("headers")) {
                throw new IllegalArgumentException("mcpServers.auth.mode=none must not carry secretRef or headers");
            }
            return JsonNodeFactory.instance.objectNode().put("mode", "none");
        }
        boolean hasSecret = auth.has("secretRef");
        boolean hasHeaders = auth.has("headers");
        if (!hasSecret && !hasHeaders) {
            // 皆空且 mode≠none → fail-closed
            throw new IllegalArgumentException("mcpServers.auth requires secretRef and/or headers unless mode=none");
        }
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        if (hasSecret) {
            String ref = text(auth.get("secretRef"), "mcpServers.auth.secretRef");
            if (!SECRET_REF.matcher(ref).matches()) {
                throw new IllegalArgumentException("mcpServers.auth.secretRef format invalid");
            }
            // MVP 发布门禁：secretRef 必须可解析（不回显明文）
            if (!secrets.isResolvable(ref)) {
                throw new IllegalArgumentException("mcpServers.auth.secretRef is not resolvable");
            }
            out.put("secretRef", ref);
        }
        if (hasHeaders) {
            out.set("headers", validateHeaders(auth.get("headers")));
        }
        return out;
    }

    private static ObjectNode validateHeaders(JsonNode headers) {
        if (headers == null || !headers.isObject() || headers.size() == 0 || headers.size() > MAX_HEADERS) {
            throw new IllegalArgumentException("mcpServers.auth.headers must be a non-empty object with at most " + MAX_HEADERS + " entries");
        }
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        Iterator<Map.Entry<String, JsonNode>> fields = headers.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String name = field.getKey();
            if (!HEADER_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("mcpServers.auth.headers name invalid");
            }
            // 会话/凭据类头名必须走 secretRef；弱黑名单不得让 Cookie / api-key 变体落入非密 headers
            if (isSensitiveHeaderName(name)) {
                throw new IllegalArgumentException("sensitive header must use auth.secretRef: " + name);
            }
            String value = text(field.getValue(), "mcpServers.auth.headers.value");
            if (value.length() > 1024) {
                throw new IllegalArgumentException("mcpServers.auth.headers value too long");
            }
            out.put(name, value);
        }
        return out;
    }

    /**
     * 判定非密 headers 是否携带敏感头名（大小写不敏感，连字符/下划线归一）
     *
     * @param name 原始头名；不可空
     * @return true 表示必须拒绝并改走 secretRef
     */
    static boolean isSensitiveHeaderName(String name) {
        String normalized = name.toLowerCase(Locale.ROOT).replace('_', '-');
        if ("authorization".equals(normalized)
                || "proxy-authorization".equals(normalized)
                || "cookie".equals(normalized)
                || "set-cookie".equals(normalized)) {
            return true;
        }
        if (normalized.contains("token")
                || normalized.contains("password")
                || normalized.contains("secret")
                || normalized.contains("api-key")
                || normalized.contains("apikey")
                || normalized.contains("access-key")
                || normalized.contains("accesskey")
                || normalized.contains("session")) {
            return true;
        }
        return false;
    }

    private static ArrayNode validateAllowlist(JsonNode allowlist) {
        if (allowlist == null || !allowlist.isArray() || allowlist.size() > MAX_ALLOWLIST) {
            throw new IllegalArgumentException("toolAllowlist must be an array with at most " + MAX_ALLOWLIST + " entries");
        }
        ArrayNode out = JsonNodeFactory.instance.arrayNode();
        Set<String> seen = new HashSet<>();
        for (JsonNode item : allowlist) {
            String tool = text(item, "toolAllowlist item");
            if (!ID.matcher(tool).matches() || !seen.add(tool)) {
                throw new IllegalArgumentException("toolAllowlist item invalid or duplicate");
            }
            out.add(tool);
        }
        // [] = deny-all：合法，挂载后不对模型暴露 tool
        return out;
    }

    private static Map<String, JsonNode> indexSlots(JsonNode slots) {
        Map<String, JsonNode> indexed = new LinkedHashMap<>();
        if (slots == null || slots.isNull() || slots.isMissingNode()) {
            return indexed;
        }
        if (!slots.isArray()) {
            throw new IllegalArgumentException("remoteMcpSlots must be an array");
        }
        for (JsonNode slot : slots) {
            if (slot != null && slot.path("id").isTextual()) {
                indexed.put(slot.get("id").asText(), slot);
            }
        }
        return indexed;
    }

    private static Set<String> requiredSlotIds(Map<String, JsonNode> slotById) {
        Set<String> required = new HashSet<>();
        for (Map.Entry<String, JsonNode> entry : slotById.entrySet()) {
            if (entry.getValue().path("required").asBoolean(false)) {
                required.add(entry.getKey());
            }
        }
        return required;
    }

    private static void requireEmptySlotsWhenNoServers(JsonNode slots) {
        Map<String, JsonNode> slotById = indexSlots(slots);
        Set<String> required = requiredSlotIds(slotById);
        if (!required.isEmpty()) {
            throw new IllegalArgumentException("required remoteMcpSlots missing values: " + required);
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isTextual() || node.asText().isEmpty()) {
            throw new IllegalArgumentException(field + " must be a non-empty string");
        }
        return node.asText();
    }
}
