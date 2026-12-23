package com.vertex.service.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.vertex.model.entity.strategy.TargetState;
import org.apache.ibatis.annotations.Mapper;

/**
 * 慢腿目标档位策略状态 Mapper（stg_target_state）
 */
@Mapper
public interface TargetStateMapper extends BaseMapper<TargetState> {
}
