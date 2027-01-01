package com.vertex.service.strategy.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.vertex.model.entity.strategy.StrategyTp;
import org.apache.ibatis.annotations.Mapper;

/** 策略的止盈挂单开关（读写）；order-service 另有只读引用 */
@Mapper
public interface StrategyTpMapper extends BaseMapper<StrategyTp> {
}
