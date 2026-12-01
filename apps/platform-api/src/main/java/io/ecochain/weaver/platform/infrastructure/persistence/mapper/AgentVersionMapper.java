package io.ecochain.weaver.platform.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.ecochain.weaver.platform.infrastructure.persistence.dataobject.AgentVersionDataObject;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface AgentVersionMapper extends BaseMapper<AgentVersionDataObject> {
}
