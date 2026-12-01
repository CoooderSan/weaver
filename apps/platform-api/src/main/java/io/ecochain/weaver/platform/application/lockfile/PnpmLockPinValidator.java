package io.ecochain.weaver.platform.application.lockfile;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Iterator;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * importer specifier 必须 exact pin；禁止 caret/tilde/星号/latest/范围，避免 digest 断链
 */
public final class PnpmLockPinValidator {
    /**
     * 简化 semver 精确 pin：避免嵌套重复量词在超长输入上栈溢出
     */
    private static final Pattern EXACT_SEMVER = Pattern.compile(
            "^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?$");

    private PnpmLockPinValidator() {
    }

    /**
     * 校验一份 lock 的全部 importer specifier
     *
     * @param lockfile 已解析的 pnpm lock；不可空
     */
    public static void validate(JsonNode lockfile) {
        if (lockfile == null || !lockfile.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        JsonNode importers = lockfile.get("importers");
        if (importers == null || !importers.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        Iterator<String> importerNames = importers.fieldNames();
        while (importerNames.hasNext()) {
            JsonNode importer = importers.get(importerNames.next());
            if (importer == null || !importer.isObject()) {
                throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
            }
            for (String section : PnpmLockDocuments.importerDepSections()) {
                validateSection(importer.get(section));
            }
        }
    }

    /**
     * 单个 specifier 是否为 exact pin（含 npm:name@version 别名）
     *
     * @param specifier 原始 specifier；可空
     * @return true 表示允许进入状态集合
     */
    public static boolean isExactPin(String specifier) {
        if (specifier == null) {
            return false;
        }
        String trimmed = specifier.trim();
        if (trimmed.isEmpty() || !trimmed.equals(specifier)) {
            return false;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (Objects.equals("latest", lower) || lower.contains("workspace:") || lower.contains("catalog:")
                || lower.contains("file:") || lower.contains("link:") || lower.startsWith("git")
                || lower.contains("http:") || lower.contains("https:")) {
            return false;
        }
        if (containsRangeToken(trimmed)) {
            return false;
        }
        if (trimmed.startsWith("npm:")) {
            int at = trimmed.lastIndexOf('@');
            if (at <= 4) {
                return false;
            }
            return EXACT_SEMVER.matcher(trimmed.substring(at + 1)).matches();
        }
        return EXACT_SEMVER.matcher(trimmed).matches();
    }

    /**
     * @param deps 某一类 dependencies 对象；可空
     */
    private static void validateSection(JsonNode deps) {
        if (deps == null) {
            return;
        }
        if (!deps.isObject()) {
            throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
        }
        Iterator<String> depNames = deps.fieldNames();
        while (depNames.hasNext()) {
            JsonNode entry = deps.get(depNames.next());
            if (entry == null || !entry.isObject()) {
                throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
            }
            JsonNode specifier = entry.get("specifier");
            if (specifier == null || !specifier.isTextual() || specifier.textValue().isBlank()) {
                throw new LockfileException(LockfileException.Kind.INVALID_REQUEST);
            }
            if (!isExactPin(specifier.textValue())) {
                throw new LockfileException(LockfileException.Kind.PIN_REQUIRED);
            }
        }
    }

    /**
     * @param specifier 原始 specifier
     * @return 是否含范围比较符
     */
    private static boolean containsRangeToken(String specifier) {
        for (int index = 0; index < specifier.length(); index++) {
            char character = specifier.charAt(index);
            if (character == '^' || character == '~' || character == '*' || character == '>'
                    || character == '<' || character == '|') {
                return true;
            }
        }
        return specifier.contains(" - ");
    }
}
