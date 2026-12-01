package io.ecochain.weaver.platform.infrastructure.kubernetes;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ecochain.weaver.platform.application.pool.KubernetesWorkloadClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Q4 池回收用的 K8s 客户端装配：默认 noop，显式启用后走 in-cluster HTTP
 */
@Configuration
public class PoolKubernetesConfiguration {

    /**
     * 装配工作负载客户端（路径模板来自配置，避免源码硬编码 URI）
     *
     * @param enabled 是否启用真实 K8s 调用
     * @param json JSON；不可空
     * @param connectTimeout 连接超时
     * @param requestTimeout 请求超时
     * @param scalePath Scale 路径模板
     * @param deployPath Deployment 路径模板
     * @param hpaPath 单个 HPA 路径模板
     * @param hpaCollectionPath HPA 集合路径模板
     * @param pdbPath 单个 PDB 路径模板
     * @param pdbCollectionPath PDB 集合路径模板
     * @return 客户端
     */
    @Bean
    KubernetesWorkloadClient kubernetesWorkloadClient(
            @Value("${weaver.platform.pool.kubernetes.enabled:false}") boolean enabled,
            ObjectMapper json,
            @Value("${weaver.platform.pool.kubernetes.connect-timeout:PT2S}") Duration connectTimeout,
            @Value("${weaver.platform.pool.kubernetes.request-timeout:PT10S}") Duration requestTimeout,
            @Value("${weaver.platform.pool.kubernetes.scale-path}") String scalePath,
            @Value("${weaver.platform.pool.kubernetes.deploy-path}") String deployPath,
            @Value("${weaver.platform.pool.kubernetes.hpa-path}") String hpaPath,
            @Value("${weaver.platform.pool.kubernetes.hpa-collection-path}") String hpaCollectionPath,
            @Value("${weaver.platform.pool.kubernetes.pdb-path}") String pdbPath,
            @Value("${weaver.platform.pool.kubernetes.pdb-collection-path}") String pdbCollectionPath) {
        // 生产读真实 in-cluster env；缺失时由 inCluster fail-fast，不得静默 noop
        return kubernetesWorkloadClient(
                enabled,
                json,
                connectTimeout,
                requestTimeout,
                new KubernetesApiPathTemplates(
                        scalePath, deployPath, hpaPath, hpaCollectionPath, pdbPath, pdbCollectionPath),
                KubernetesInClusterEndpoint.fromProcessEnv());
    }

    /**
     * 可注入路径模板与 in-cluster 端点的装配（包内单测隔离 Argo/K8s 宿主机 env）
     *
     * @param enabled 是否启用真实 K8s 调用
     * @param json JSON；不可空
     * @param connectTimeout 连接超时；不可空
     * @param requestTimeout 请求超时；不可空
     * @param paths API 路径模板；不可空
     * @param endpoint 服务发现与 SA 路径；不可空
     * @return 客户端
     */
    KubernetesWorkloadClient kubernetesWorkloadClient(
            boolean enabled,
            ObjectMapper json,
            Duration connectTimeout,
            Duration requestTimeout,
            KubernetesApiPathTemplates paths,
            KubernetesInClusterEndpoint endpoint) {
        if (!enabled) {
            return new NoOpKubernetesWorkloadClient();
        }
        return HttpKubernetesWorkloadClient.inCluster(
                json, connectTimeout, requestTimeout, paths, endpoint);
    }
}
