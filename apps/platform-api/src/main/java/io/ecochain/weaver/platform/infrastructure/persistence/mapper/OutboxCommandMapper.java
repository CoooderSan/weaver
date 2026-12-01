package io.ecochain.weaver.platform.infrastructure.persistence.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import io.ecochain.weaver.platform.infrastructure.persistence.dataobject.OutboxDataObject;

@Mapper
public interface OutboxCommandMapper {
    List<OutboxDataObject> claimPending(@Param("leaseOwner") String leaseOwner,
                                        @Param("limit") int limit,
                                        @Param("leaseExpiresAt") OffsetDateTime leaseExpiresAt,
                                        @Param("now") OffsetDateTime now);

    int publish(@Param("eventId") UUID eventId,
                @Param("leaseOwner") String leaseOwner,
                @Param("fencingToken") long fencingToken,
                @Param("now") OffsetDateTime now);

    int retry(@Param("eventId") UUID eventId,
              @Param("leaseOwner") String leaseOwner,
              @Param("fencingToken") long fencingToken,
              @Param("availableAt") OffsetDateTime availableAt);
}
