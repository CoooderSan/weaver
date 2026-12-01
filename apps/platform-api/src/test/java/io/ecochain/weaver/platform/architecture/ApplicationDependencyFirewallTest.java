package io.ecochain.weaver.platform.architecture;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Keeps the application layer provider-neutral: it must not import infrastructure adapters,
 * and RunDispatcher must read only the snapshot port.
 */
class ApplicationDependencyFirewallTest {
    private static final Pattern FORBIDDEN_IMPORT = Pattern.compile(
            "^\\s*import\\s+(?:static\\s+)?"
                    + "io\\.ecochain\\.weaver\\.platform\\.infrastructure\\.",
            Pattern.MULTILINE);

    /**
     * 校验 application 层源码不直接依赖 infrastructure 适配器
     *
     * @throws IOException 无法读取源文件时抛出
     */
    @Test
    void applicationSourcesDoNotImportInfrastructureTypes() throws IOException {
        Path sourceRoot = Path.of(System.getProperty("basedir", "."), "src/main/java")
                .toAbsolutePath().normalize()
                .resolve("io/ecochain/weaver/platform/application");
        assertThat(Files.isDirectory(sourceRoot)).as("application source root").isTrue();

        List<String> violations = new ArrayList<>();
        try (var files = Files.walk(sourceRoot)) {
            files.filter(path -> path.toString().endsWith(".java"))
                    .forEach(path -> collectForbiddenImports(path, violations));
        }

        assertThat(violations).as("infrastructure imports in the application layer").isEmpty();
    }

    /**
     * 校验 RunDispatcher 只依赖 provider-neutral 的 RuntimeDispatchSnapshotPort
     *
     * @throws IOException 无法读取源文件时抛出
     */
    @Test
    void runDispatcherReadsOnlyTheProviderNeutralSnapshotPort() throws IOException {
        Path dispatcher = Path.of(System.getProperty("basedir", "."), "src/main/java")
                .toAbsolutePath().normalize()
                .resolve("io/ecochain/weaver/platform/infrastructure/runtime/RunDispatcher.java");
        String source = Files.readString(dispatcher);

        assertThat(source).contains("RuntimeDispatchSnapshotPort");
        assertThat(source).doesNotContain("PlatformRepository.DispatchData", "loadDispatchData(");
    }

    /**
     * 收集命中禁止 import 模式的源文件路径
     *
     * @param source 待检查的 Java 源文件，不可为空
     * @param violations 违规列表，由调用方提供，本方法向其中追加
     */
    private static void collectForbiddenImports(Path source, List<String> violations) {
        try {
            String text = Files.readString(source);
            if (FORBIDDEN_IMPORT.matcher(text).find()) {
                violations.add(source + " imports a provider adapter");
            }
        } catch (IOException error) {
            throw new AssertionError("Cannot read source file " + source, error);
        }
    }
}
