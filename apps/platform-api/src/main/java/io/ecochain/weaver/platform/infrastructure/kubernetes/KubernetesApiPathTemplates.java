package io.ecochain.weaver.platform.infrastructure.kubernetes;

import java.util.Objects;

/**
 * K8s HTTP 客户端的 API 路径模板（由配置注入，避免源码硬编码 URI）
 *
 * @param scalePathTemplate Scale 子资源路径模板（namespace、deployment）；不可空
 * @param deployPathTemplate Deployment 路径模板；不可空
 * @param hpaPathTemplate 单个 HPA 路径模板；不可空
 * @param hpaCollectionPathTemplate HPA 集合路径模板；不可空
 * @param pdbPathTemplate 单个 PDB 路径模板；不可空
 * @param pdbCollectionPathTemplate PDB 集合路径模板；不可空
 */
public record KubernetesApiPathTemplates(
        String scalePathTemplate,
        String deployPathTemplate,
        String hpaPathTemplate,
        String hpaCollectionPathTemplate,
        String pdbPathTemplate,
        String pdbCollectionPathTemplate) {

    /**
     * @param scalePathTemplate Scale 路径；不可空
     * @param deployPathTemplate Deployment 路径；不可空
     * @param hpaPathTemplate HPA 路径；不可空
     * @param hpaCollectionPathTemplate HPA 集合路径；不可空
     * @param pdbPathTemplate PDB 路径；不可空
     * @param pdbCollectionPathTemplate PDB 集合路径；不可空
     */
    public KubernetesApiPathTemplates {
        Objects.requireNonNull(scalePathTemplate, "scalePathTemplate");
        Objects.requireNonNull(deployPathTemplate, "deployPathTemplate");
        Objects.requireNonNull(hpaPathTemplate, "hpaPathTemplate");
        Objects.requireNonNull(hpaCollectionPathTemplate, "hpaCollectionPathTemplate");
        Objects.requireNonNull(pdbPathTemplate, "pdbPathTemplate");
        Objects.requireNonNull(pdbCollectionPathTemplate, "pdbCollectionPathTemplate");
    }
}
