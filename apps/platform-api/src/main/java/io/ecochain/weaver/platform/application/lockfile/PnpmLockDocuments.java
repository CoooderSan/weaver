package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.ecochain.weaver.platform.application.publication.WeaverCanonicalJson;
import org.yaml.snakeyaml.LoaderOptions;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

/**
 * pnpm lock v9 的 YAML 解析/稳定写出；digest 仍走 canonical JSON 而非 YAML 文本
 */
public final class PnpmLockDocuments {
    private static final BigDecimal LOCKFILE_V9 = new BigDecimal("9.0");
    private static final List<String> IMPORTER_DEP_SECTIONS = List.of(
            "dependencies", "devDependencies", "optionalDependencies", "peerDependencies");
    private static final ObjectMapper YAML = yamlMapper();

    private PnpmLockDocuments() {
    }

    /**
     * 解析 pnpm-lock.yaml 正文为对象树；拒绝超限、重复键和无法识别的 v9 以外版本
     *
     * @param text YAML 正文；不可空
     * @return 根对象
     */
    public static ObjectNode parse(String text) {
        if (text == null) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 1 || bytes.length > WeaverCanonicalJson.MAX_BYTES) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        final JsonNode root;
        try {
            root = YAML.readTree(text);
        } catch (Exception failure) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        if (root == null || !root.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        requireV9(root);
        requireObject(root, "importers");
        requireObject(root, "packages");
        requireObject(root, "snapshots");
        JsonNode settings = root.get("settings");
        if (settings != null && !settings.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        return (ObjectNode) root;
    }

    /**
     * 将并集对象写成稳定 key 排序的 YAML，作为 GET latest 的 content
     *
     * @param document 并集根对象；不可空
     * @return YAML 文本
     */
    public static String toYaml(JsonNode document) {
        Objects.requireNonNull(document, "document");
        try {
            String yaml = YAML.writeValueAsString(sortKeys(document));
            byte[] bytes = yaml.getBytes(StandardCharsets.UTF_8);
            if (bytes.length < 1 || bytes.length > WeaverCanonicalJson.MAX_BYTES) {
                throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
            }
            return yaml;
        } catch (JsonProcessingException failure) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
    }

    /**
     * pnpm v9 importer 中带 specifier/version 对象的依赖段，供 pin 校验与并集共用
     *
     * @return 不可变段名列表
     */
    public static List<String> importerDepSections() {
        return IMPORTER_DEP_SECTIONS;
    }

    /**
     * lockfileVersion 只接受字符串 "9.0" 或数值 9.0
     *
     * @param document 根对象
     */
    public static void requireV9(JsonNode document) {
        JsonNode version = document == null ? null : document.get("lockfileVersion");
        boolean textOk = version != null && version.isTextual() && Objects.equals("9.0", version.textValue());
        boolean numberOk = version != null && version.isNumber()
                && version.decimalValue().compareTo(LOCKFILE_V9) == 0;
        if (!textOk && !numberOk) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
    }

    /**
     * UTF-16 排序对象键，保证写出稳定
     *
     * @param node 任意节点；可空
     * @return 排序后的拷贝；null 保持 null
     */
    public static JsonNode sortKeys(JsonNode node) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isArray()) {
            ArrayNode copy = JsonNodeFactory.instance.arrayNode();
            for (JsonNode child : node) {
                copy.add(sortKeys(child));
            }
            return copy;
        }
        if (!node.isObject()) {
            return node;
        }
        List<String> keys = new ArrayList<>();
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            keys.add(names.next());
        }
        keys.sort(String::compareTo);
        ObjectNode sorted = JsonNodeFactory.instance.objectNode();
        for (String key : keys) {
            sorted.set(key, sortKeys(node.get(key)));
        }
        return sorted;
    }

    /**
     * @param root lock 根对象
     * @param field 必须为对象的字段名
     */
    private static void requireObject(JsonNode root, String field) {
        JsonNode value = root.get(field);
        if (value == null || !value.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
    }

    /**
     * @return 禁止重复键、限制别名与体积的 YAML Mapper
     */
    private static YAMLMapper yamlMapper() {
        LoaderOptions loader = new LoaderOptions();
        loader.setAllowDuplicateKeys(false);
        loader.setCodePointLimit(WeaverCanonicalJson.MAX_BYTES);
        loader.setMaxAliasesForCollections(50);
        loader.setNestingDepthLimit(64);
        YAMLFactory factory = YAMLFactory.builder()
                .loaderOptions(loader)
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                // pnpm v9 requires textual lockfileVersion, including after parsing the emitted YAML.
                .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
                .enable(YAMLGenerator.Feature.ALWAYS_QUOTE_NUMBERS_AS_STRINGS)
                .disable(YAMLGenerator.Feature.SPLIT_LINES)
                .build();
        return YAMLMapper.builder(factory)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
                .build();
    }
}
