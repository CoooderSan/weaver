package io.ecochain.weaver.platform.application.pool;

import io.ecochain.weaver.platform.domain.repository.RuntimeHostLineageRepository;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 平台权威 host lineage：host 冷启 hydrate / 首次登记
 */
@Service
public class RuntimeHostLineageService {
    private final RuntimeHostLineageRepository lineages;
    private final Clock clock;

    /**
     * @param lineages 投影仓储；不可空
     * @param clock 时钟；不可空
     */
    public RuntimeHostLineageService(RuntimeHostLineageRepository lineages, Clock clock) {
        this.lineages = lineages;
        this.clock = clock;
    }

    /**
     * 读取 canonical lineage
     *
     * @param runtimeId Runtime；不可空
     * @return lineage
     */
    public Optional<UUID> find(UUID runtimeId) {
        return lineages.find(Objects.requireNonNull(runtimeId, "runtimeId"));
    }

    /**
     * host 上报提议 lineage；若平台已有则返回既有权威值
     *
     * @param runtimeId Runtime；不可空
     * @param proposed 宿主提议；不可空
     * @return 平台权威 lineage
     */
    public UUID registerOrResolve(UUID runtimeId, UUID proposed) {
        return lineages.upsertCanonical(
                Objects.requireNonNull(runtimeId, "runtimeId"),
                Objects.requireNonNull(proposed, "proposed"),
                Instant.now(clock));
    }
}
