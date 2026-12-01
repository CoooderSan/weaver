package io.ecochain.weaver.platform.infrastructure.persistence.mapper;

import org.apache.ibatis.annotations.*;
import java.time.Instant;
import java.util.UUID;

@Mapper
public interface DeploymentInvocationKeyMapper {
    @Select("SELECT invocation_key FROM deployment_invocation_key WHERE deployment_id=#{id}")
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    String findKey(UUID id);

    @Select("SELECT deployment_id FROM deployment_invocation_key WHERE invocation_key=#{key}")
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    UUID findDeployment(String key);

    @Insert("""
        INSERT INTO deployment_invocation_key(deployment_id,invocation_key,created_at)
        VALUES(#{id},#{key},#{now}) ON CONFLICT DO NOTHING
        """)
    int insert(@Param("id") UUID id, @Param("key") String key, @Param("now") Instant now);
}
