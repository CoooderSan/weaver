package io.ecochain.weaver.platform.infrastructure.persistence.mapper;

import io.ecochain.weaver.platform.infrastructure.persistence.dataobject.RunDataObject;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Mapper
public interface RunCommandMapper {
    int insertIdempotently(@Param("run") RunDataObject run,
                           @Param("idempotencyScope") String idempotencyScope,
                           @Param("idempotencyKey") String idempotencyKey,
                           @Param("requestHash") String requestHash);

    RunDataObject selectByIdempotencyKey(@Param("idempotencyScope") String idempotencyScope,
                                         @Param("idempotencyKey") String idempotencyKey);

    String selectRequestHash(@Param("idempotencyScope") String idempotencyScope,
                             @Param("idempotencyKey") String idempotencyKey);

    int transition(@Param("runId") UUID runId,
                   @Param("expectedStatus") String expectedStatus,
                   @Param("targetStatus") String targetStatus,
                   @Param("expectedVersion") long expectedVersion,
                   @Param("now") OffsetDateTime now);

    List<RunDataObject> claimDispatchable(@Param("leaseOwner") String leaseOwner,
                                          @Param("limit") int limit,
                                          @Param("leaseExpiresAt") OffsetDateTime leaseExpiresAt,
                                          @Param("now") OffsetDateTime now);

    RunDataObject claimDispatchableById(@Param("runId") UUID runId,
                                         @Param("leaseOwner") String leaseOwner,
                                         @Param("leaseExpiresAt") OffsetDateTime leaseExpiresAt,
                                         @Param("now") OffsetDateTime now);

    int renewLease(@Param("runId") UUID runId,
                   @Param("leaseOwner") String leaseOwner,
                   @Param("fencingToken") long fencingToken,
                   @Param("leaseExpiresAt") OffsetDateTime leaseExpiresAt,
                   @Param("now") OffsetDateTime now);
}
