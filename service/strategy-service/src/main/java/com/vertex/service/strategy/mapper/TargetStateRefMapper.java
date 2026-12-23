package com.vertex.service.strategy.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.vertex.model.entity.strategy.TargetState;
import org.apache.ibatis.annotations.Mapper;

/**
 * 慢腿状态表只读引用 Mapper（strategy-service 专用）
 * <p>
 * strategy-service 不依赖 order-service 模块，通过本 Mapper 直接读取 stg_target_state，
 * 取 last_bar_time 判断哪些 4h K 线还没处理。该表只由订单服务写入。
 * 与 order-service 的 TargetStateMapper 操作同一张表，类名不同以免 Bean 名冲突。
 * </p>
 */
@Mapper
public interface TargetStateRefMapper extends BaseMapper<TargetState> {
}
