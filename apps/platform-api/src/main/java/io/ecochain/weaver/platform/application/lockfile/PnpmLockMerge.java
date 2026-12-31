package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.ecochain.weaver.platform.domain.model.LockContribution;
import io.ecochain.weaver.platform.domain.model.LockSourceKind;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多份已校验 pnpm lock v9 的并集：同 key 去重，不同 pin 多版本共存，同 pin 不同 peer 图拒绝
 */
public final class PnpmLockMerge {
    private PnpmLockMerge() {
    }

    /**
     * 合并结果：canonical digest 对应的 YAML content 与根对象
     *
     * @param document 并集根对象
     * @param yaml 稳定 YAML
     * @param stateDigest sha256 digest
     */
    public record Result(ObjectNode document, String yaml, String stateDigest) {
    }

    /**
     * 一份待合并贡献
     *
     * @param sourceKind 来源；platform 的 settings 优先
     * @param lockfile 已解析 lock
     */
    public record Source(LockSourceKind sourceKind, JsonNode lockfile) {
    }

    /**
     * 按登记顺序合并；相同 packages/snapshots key 必须深度一致
     *
     * @param sources 已校验贡献，先登记者在前；不可空且非空
     * @return 并集
     */
    public static Result merge(List<Source> sources) {
        if (sources == null || sources.isEmpty()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        ObjectNode packages = JsonNodeFactory.instance.objectNode();
        ObjectNode snapshots = JsonNodeFactory.instance.objectNode();
        LinkedHashMap<String, List<String>> versionsByName = new LinkedHashMap<>();
        JsonNode settings = null;
        JsonNode platformSettings = null;
        for (Source source : sources) {
            if (source == null || source.lockfile() == null || source.sourceKind() == null) {
                throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
            }
            PnpmLockDocuments.requireV9(source.lockfile());
            PnpmLockPinValidator.validate(source.lockfile());
            unionMap(packages, object(source.lockfile(), "packages"));
            unionMap(snapshots, object(source.lockfile(), "snapshots"));
            collectImporters(source.lockfile(), versionsByName);
            JsonNode candidate = source.lockfile().get("settings");
            if (settings == null && candidate != null && candidate.isObject()) {
                settings = candidate;
            }
            if (source.sourceKind() == LockSourceKind.PLATFORM && candidate != null && candidate.isObject()) {
                platformSettings = candidate;
            }
        }
        ObjectNode merged = JsonNodeFactory.instance.objectNode();
        merged.put("lockfileVersion", "9.0");
        JsonNode chosenSettings = platformSettings != null ? platformSettings : settings;
        if (chosenSettings != null) {
            merged.set("settings", chosenSettings.deepCopy());
        }
        merged.set("importers", syntheticImporter(versionsByName));
        merged.set("packages", packages);
        merged.set("snapshots", snapshots);
        String yaml = PnpmLockDocuments.toYaml(merged);
        return new Result(merged, yaml, LockDigest.of(merged));
    }

    /**
     * 从已持久化贡献解析并合并
     *
     * @param contributions 仓储列出的贡献；不可空且非空
     * @return 并集
     */
    public static Result mergeContributions(List<LockContribution> contributions) {
        if (contributions == null || contributions.isEmpty()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        List<Source> sources = new ArrayList<>(contributions.size());
        for (LockContribution contribution : contributions) {
            sources.add(new Source(contribution.sourceKind(), PnpmLockDocuments.parse(contribution.lockfileText())));
        }
        return merge(sources);
    }

    /**
     * 按 key 并入 packages/snapshots；已存在则深度相等，否则冲突
     *
     * @param target 累积 map
     * @param incoming 本份贡献
     */
    private static void unionMap(ObjectNode target, JsonNode incoming) {
        Iterator<String> names = incoming.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            JsonNode value = incoming.get(key);
            JsonNode existing = target.get(key);
            if (existing == null) {
                target.set(key, value.deepCopy());
                continue;
            }
            // 同 name@version（含 peer 后缀 key）必须 integrity/解析字段完全一致
            if (!existing.equals(value)) {
                throw new LockfileException(LockfileException.Kind.PACKAGE_CONFLICT);
            }
        }
    }

    /**
     * 按登记顺序收集各 importer 引用的包名与 resolved version
     *
     * @param lockfile 一份 lock
     * @param versionsByName 包名到 version 列表（先登记优先）
     */
    private static void collectImporters(JsonNode lockfile,
                                         LinkedHashMap<String, List<String>> versionsByName) {
        JsonNode importers = object(lockfile, "importers");
        Iterator<String> importerNames = importers.fieldNames();
        while (importerNames.hasNext()) {
            collectImporter(importers.get(importerNames.next()), versionsByName);
        }
    }

    /**
     * 收集单个 importer 各依赖段的包名与 resolved version
     *
     * @param importer importer 对象
     * @param versionsByName 累积表
     */
    private static void collectImporter(JsonNode importer,
                                        LinkedHashMap<String, List<String>> versionsByName) {
        if (importer == null || !importer.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        for (String section : PnpmLockDocuments.importerDepSections()) {
            collectDependencySection(importer.get(section), versionsByName);
        }
    }

    /**
     * 收集一个 dependencies 段；缺省段跳过，非对象拒绝
     * 同一 exact pin 若 peer 后缀不同则冲突：一张镜像一个 Node，装不下两套 peer 图
     *
     * @param deps 依赖对象；可空
     * @param versionsByName 累积表，value 为完整 resolved（可含 peer 后缀）
     */
    private static void collectDependencySection(JsonNode deps,
                                                 LinkedHashMap<String, List<String>> versionsByName) {
        if (deps == null) {
            return;
        }
        if (!deps.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        Iterator<String> depNames = deps.fieldNames();
        while (depNames.hasNext()) {
            String name = depNames.next();
            JsonNode entry = deps.get(name);
            JsonNode versionNode = entry == null ? null : entry.get("version");
            if (versionNode == null || !versionNode.isTextual() || versionNode.textValue().isBlank()) {
                throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
            }
            String resolved = versionNode.textValue();
            List<String> versions = versionsByName.computeIfAbsent(name, key -> new ArrayList<>());
            if (versions.contains(resolved)) {
                continue;
            }
            String incomingPin = pin(resolved);
            for (String existing : versions) {
                if (incomingPin.equals(pin(existing))) {
                    throw new LockfileException(LockfileException.Kind.PACKAGE_CONFLICT);
                }
            }
            versions.add(resolved);
        }
    }

    /**
     * 合成单一 importer `.`；多版本用 name__version alias
     *
     * @param versionsByName 包名到 resolved versions
     * @return importers 对象
     */
    private static ObjectNode syntheticImporter(LinkedHashMap<String, List<String>> versionsByName) {
        ObjectNode dependencies = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, List<String>> entry : versionsByName.entrySet()) {
            String name = entry.getKey();
            List<String> versions = entry.getValue();
            // pnpm aliases encode the package name in both the specifier and resolved reference.
            String first = versions.get(0);
            String firstPin = pin(first);
            dependencies.set(name, depEntry(firstPin.contains("@") ? "npm:" + firstPin : firstPin, first));
            for (int index = 1; index < versions.size(); index++) {
                String resolved = versions.get(index);
                String pin = pin(resolved);
                String alias = name + "__" + pin.substring(pin.lastIndexOf('@') + 1);
                if (versionsByName.containsKey(alias) || dependencies.has(alias)) {
                    throw new LockfileException(LockfileException.Kind.PACKAGE_CONFLICT);
                }
                String prefix = pin.contains("@") ? "" : name + "@";
                dependencies.set(alias, depEntry("npm:" + prefix + pin, prefix + resolved));
            }
        }
        ObjectNode rootImporter = JsonNodeFactory.instance.objectNode();
        if (!dependencies.isEmpty()) {
            rootImporter.set("dependencies", dependencies);
        }
        ObjectNode importers = JsonNodeFactory.instance.objectNode();
        importers.set(".", rootImporter);
        return importers;
    }

    /**
     * @param specifier exact pin 或 npm alias
     * @param version resolved version（可含 peer 后缀）
     * @return importer 依赖条目
     */
    private static ObjectNode depEntry(String specifier, String version) {
        ObjectNode entry = JsonNodeFactory.instance.objectNode();
        entry.put("specifier", specifier);
        entry.put("version", version);
        return entry;
    }

    /**
     * @param resolved importer version 字段
     * @return 去掉 peer 后缀的 exact version
     */
    private static String pin(String resolved) {
        int paren = resolved.indexOf('(');
        return paren < 0 ? resolved : resolved.substring(0, paren);
    }

    /**
     * @param lockfile 根对象
     * @param field 对象字段
     * @return 该对象节点
     */
    private static JsonNode object(JsonNode lockfile, String field) {
        JsonNode value = lockfile.get(field);
        if (value == null || !value.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        return value;
    }
}
