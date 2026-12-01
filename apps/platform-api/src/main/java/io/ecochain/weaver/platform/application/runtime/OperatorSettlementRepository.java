package io.ecochain.weaver.platform.application.runtime;

import java.util.Optional;

public interface OperatorSettlementRepository {
    OperatorSettlement.Receipt settle(OperatorSettlement.Request request);
    Optional<OperatorSettlement.Receipt> find(String idempotencyKey);
}
