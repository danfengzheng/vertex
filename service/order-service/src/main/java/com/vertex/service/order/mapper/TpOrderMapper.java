package com.vertex.service.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.vertex.model.entity.trading.TpOrder;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface TpOrderMapper extends BaseMapper<TpOrder> {
}
