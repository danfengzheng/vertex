package com.vertex.service.strategy.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.vertex.model.entity.strategy.TargetRebalance;
import org.apache.ibatis.annotations.Mapper;

/**
 * 慢腿调仓记录只读引用 Mapper（strategy-service 专用）。
 * <p>
 * strategy-service 不依赖 order-service 主代码，通过本 Mapper 只读 stg_target_rebalance
 * （该表由订单服务写入）。与 order-service 的 TargetRebalanceMapper 操作同一张表，
 * 类名不同以免 Bean 名冲突。
 * </p>
 */
@Mapper
public interface TargetRebalanceRefMapper extends BaseMapper<TargetRebalance> {
}
