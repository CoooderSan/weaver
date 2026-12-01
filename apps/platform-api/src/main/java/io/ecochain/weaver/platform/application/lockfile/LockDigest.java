package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;

/**
 * stateDigest / contributionDigest：四字段 canonical JSON 的 SHA-256，口径对齐 Pi SDK closure
 */
public final class LockDigest {
    private LockDigest() {
    }

    /**
     * 对 {lockfileVersion, importers, packages, snapshots} 做 UTF-16 排序 canonical 哈希
     *
     * @param lockfile 已解析 lock；不可空，且四字段均为对象（lockfileVersion 除外）
     * @return sha256: + 小写 hex
     */
    public static String of(JsonNode lockfile) {
        if (lockfile == null || !lockfile.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        PnpmLockDocuments.requireV9(lockfile);
        ObjectNode scope = JsonNodeFactory.instance.objectNode();
        scope.set("importers", objectOrEmpty(lockfile, "importers"));
        scope.put("lockfileVersion", "9.0");
        scope.set("packages", objectOrEmpty(lockfile, "packages"));
        scope.set("snapshots", objectOrEmpty(lockfile, "snapshots"));
        try {
            return WeaverCanonicalJson.digest(scope);
        } catch (IllegalArgumentException failure) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
    }

    /**
     * @param lockfile 根对象
     * @param field importers/packages/snapshots
     * @return 对象节点或空对象
     */
    private static JsonNode objectOrEmpty(JsonNode lockfile, String field) {
        JsonNode value = lockfile.get(field);
        if (value == null) {
            return JsonNodeFactory.instance.objectNode();
        }
        if (!value.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        return value;
    }
}
