package com.vertex.service.strategy.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.vertex.model.entity.trading.Order;
import org.apache.ibatis.annotations.Mapper;

/**
 * 订单表只读引用 Mapper（strategy-service 专用）。
 * <p>
 * strategy-service 不依赖 order-service 主代码，通过本 Mapper 只读 trd_order，
 * 用于“删除策略 / 切换 PAPER-LIVE / 改账户交易对类型前，检查是否有未确认订单”等校验。
 * 与 order-service 的 OrderMapper 操作同一张表，类名不同以免 Bean 名冲突。
 * </p>
 */
@Mapper
public interface OrderRefMapper extends BaseMapper<Order> {
}
