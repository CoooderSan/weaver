package io.ecochain.weaver.platform.application.lockfile;

/**
 * 合成 pnpm lock v9 夹具，覆盖去重 / 多版本 / 冲突，不回显真实业务 lock
 */
public final class LockfileFixtures {
    private LockfileFixtures() {
    }

    /**
     * 单包 exact pin lock
     *
     * @param name 包名
     * @param version 精确版本
     * @param integrity 伪 integrity
     * @return YAML
     */
    public static String singlePackage(String name, String version, String integrity) {
        return """
                lockfileVersion: '9.0'
                settings:
                  autoInstallPeers: true
                importers:
                  .:
                    dependencies:
                      %s:
                        specifier: %s
                        version: %s
                packages:
                  %s@%s:
                    resolution:
                      integrity: %s
                snapshots:
                  %s@%s: {}
                """.formatted(name, version, version, name, version, integrity, name, version);
    }

    /**
     * 单包 exact pin，importer version / packages key 带 peer 后缀
     *
     * @param name 包名
     * @param pin 精确 specifier，不含 peer
     * @param resolved 含 peer 后缀的 resolved，例如 1.0.0(react@18.2.0)
     * @param integrity 伪 integrity
     * @return YAML
     */
    public static String singlePackageWithPeer(String name, String pin, String resolved, String integrity) {
        String packageKey = name + "@" + resolved;
        return """
                lockfileVersion: '9.0'
                settings:
                  autoInstallPeers: true
                importers:
                  .:
                    dependencies:
                      %s:
                        specifier: %s
                        version: "%s"
                packages:
                  "%s":
                    resolution:
                      integrity: %s
                snapshots:
                  "%s": {}
                """.formatted(name, pin, resolved, packageKey, integrity, packageKey);
    }

    /**
     * 带范围 specifier 的非法 lock
     *
     * @param specifier 非法范围
     * @return YAML
     */
    public static String ranged(String specifier) {
        return """
                lockfileVersion: '9.0'
                importers:
                  .:
                    dependencies:
                      foo:
                        specifier: "%s"
                        version: 1.0.0
                packages:
                  foo@1.0.0:
                    resolution:
                      integrity: sha512-aaaa
                snapshots:
                  foo@1.0.0: {}
                """.formatted(specifier);
    }

    /**
     * @param digestPrefix 64 hex 的可区分前缀字符
     * @return 合法 imageRef
     */
    public static String imageRef(char digestPrefix) {
        return "ecochain/weaver-runtime@sha256:" + String.valueOf(digestPrefix).repeat(64);
    }
}
