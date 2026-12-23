package com.vertex.service.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.vertex.model.entity.strategy.TargetRebalance;
import org.apache.ibatis.annotations.Mapper;

/**
 * 慢腿目标档位调仓记录 Mapper（stg_target_rebalance）
 */
@Mapper
public interface TargetRebalanceMapper extends BaseMapper<TargetRebalance> {
}
