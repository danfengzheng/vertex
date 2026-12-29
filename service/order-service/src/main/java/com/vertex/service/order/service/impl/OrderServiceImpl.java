package com.vertex.service.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.vertex.api.trading.IOrderService;
import com.vertex.common.core.GlobalError;
import com.vertex.common.core.exception.BizException;
import com.vertex.common.core.page.PageResult;
import com.vertex.model.dto.trading.OrderCreateDTO;
import com.vertex.model.dto.trading.OrderQueryDTO;
import com.vertex.model.entity.trading.*;
import com.vertex.model.vo.trading.OrderVO;
import com.vertex.common.core.context.UserContext;
import com.vertex.service.order.mapper.OrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 交易订单服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderServiceImpl implements IOrderService {

    private final OrderMapper orderMapper;

    @Override
    public Long create(OrderCreateDTO dto) {
        // 这里建出的订单没有策略和市场类型，确认后会按现货下单
        if (dto.getExecutionMode() == ExecutionMode.LIVE) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(), "不支持直接创建实盘订单");
        }
        Order order = new Order();
        order.setAccountId(dto.getAccountId());
        order.setExchange(dto.getExchange());
        order.setSymbol(dto.getSymbol());
        order.setSide(dto.getSide());
        order.setOrderType(dto.getOrderType());
        order.setQuantity(dto.getQuantity());
        order.setPrice(dto.getPrice());
        order.setStatus(OrderStatus.PENDING);
        order.setTradeMode(dto.getExecutionMode());

        orderMapper.insert(order);
        return order.getId();
    }

    @Override
    public void cancel(Long id) {
        Order order = orderMapper.selectById(id);
        if (order == null) {
            throw new BizException(GlobalError.TRADE_ORDER_NOT_FOUND);
        }
        if (order.getStatus() != OrderStatus.PENDING && order.getStatus() != OrderStatus.SUBMITTED) {
            throw new BizException(GlobalError.TRADE_ORDER_CANNOT_CANCEL);
        }
        // 已提交的合约平仓单可能已在交易所成交，这里只改本地状态会让系统再平一次
        // 开仓单（含 TARGET 加仓、挂着的限价单）同样不能只改本地状态，否则成交会漏记
        if (order.getStatus() == OrderStatus.SUBMITTED && order.getClientOrderId() != null
                && (order.isReduceOnly() || order.getClientOrderId().startsWith("vxt")
                || order.getClientOrderId().startsWith("vxo")
                || order.getClientOrderId().startsWith("vxs"))) {
            throw new BizException(GlobalError.TRADE_ORDER_CANNOT_CANCEL);
        }
        // 按读到的状态更新：期间订单被确认或成交时，不能再改成已取消
        OrderStatus readStatus = order.getStatus();
        order.setStatus(OrderStatus.CANCELLED);
        int rows = orderMapper.update(order, new LambdaUpdateWrapper<Order>()
                .eq(Order::getId, id)
                .eq(Order::getStatus, readStatus));
        if (rows != 1) {
            throw new BizException(GlobalError.TRADE_ORDER_CANNOT_CANCEL.getCode(), "订单已处理，请刷新后查看");
        }
    }

    @Override
    public void confirm(Long id) {
        Order order = orderMapper.selectById(id);
        if (order == null) {
            throw new BizException(GlobalError.TRADE_ORDER_NOT_FOUND);
        }
        if (order.getStatus() != OrderStatus.PENDING) {
            throw new BizException(GlobalError.TRADE_ORDER_CANNOT_CANCEL);
        }
        // 标记为 SUBMITTED，由 TradeExecutionService 实际执行
        order.setStatus(OrderStatus.SUBMITTED);
        orderMapper.updateById(order);
    }

    @Override
    public void reject(Long id) {
        Order order = orderMapper.selectById(id);
        if (order == null) {
            throw new BizException(GlobalError.TRADE_ORDER_NOT_FOUND);
        }
        if (order.getStatus() != OrderStatus.PENDING) {
            throw new BizException(GlobalError.TRADE_ORDER_CANNOT_CANCEL);
        }
        order.setStatus(OrderStatus.REJECTED);
        orderMapper.updateById(order);
    }

    @Override
    public OrderVO getById(Long id) {
        Order order = orderMapper.selectById(id);
        if (order == null) {
            throw new BizException(GlobalError.TRADE_ORDER_NOT_FOUND);
        }
        if (!UserContext.isAdmin() && !Objects.equals(order.getCreateBy(), UserContext.getUserId())) {
            throw new BizException(GlobalError.FORBIDDEN);
        }
        return toVO(order);
    }

    @Override
    public PageResult<OrderVO> page(OrderQueryDTO query) {
        Page<Order> page = new Page<>(query.getPageNum(), query.getPageSize());

        LambdaQueryWrapper<Order> wrapper = new LambdaQueryWrapper<Order>()
                .eq(Order::getDeleted, 0);

        if (!UserContext.isAdmin()) {
            wrapper.eq(Order::getCreateBy, UserContext.getUserId());
        }

        wrapper.eq(query.getStrategyId() != null, Order::getStrategyId, query.getStrategyId())
                .eq(query.getExchange() != null, Order::getExchange, query.getExchange())
                .eq(query.getSymbol() != null, Order::getSymbol, query.getSymbol())
                .eq(query.getSide() != null, Order::getSide, query.getSide())
                .eq(query.getStatus() != null, Order::getStatus, query.getStatus())
                .eq(query.getTradeMode() != null, Order::getTradeMode, query.getTradeMode())
                .ge(query.getStartTime() != null, Order::getCreateTime,
                        query.getStartTime() != null ?
                                LocalDateTime.ofEpochSecond(query.getStartTime() / 1000, 0, ZoneOffset.ofHours(8)) : null)
                .le(query.getEndTime() != null, Order::getCreateTime,
                        query.getEndTime() != null ?
                                LocalDateTime.ofEpochSecond(query.getEndTime() / 1000, 0, ZoneOffset.ofHours(8)) : null)
                .orderByDesc(Order::getCreateTime);

        Page<Order> result = orderMapper.selectPage(page, wrapper);
        List<OrderVO> records = result.getRecords().stream()
                .map(this::toVO)
                .collect(Collectors.toList());

        return PageResult.of(result.getTotal(), records);
    }

    private OrderVO toVO(Order order) {
        return OrderVO.builder()
                .id(order.getId())
                .strategyId(order.getStrategyId())
                .accountId(order.getAccountId())
                .signalId(order.getSignalId())
                .exchange(order.getExchange())
                .symbol(order.getSymbol())
                .side(order.getSide())
                .orderType(order.getOrderType())
                .quantity(order.getQuantity())
                .price(order.getPrice())
                .filledQuantity(order.getFilledQuantity())
                .filledPrice(order.getFilledPrice())
                .fee(order.getFee())
                .status(order.getStatus())
                .tradeMode(order.getTradeMode())
                .exchangeOrderId(order.getExchangeOrderId())
                .errorMsg(order.getErrorMsg())
                .createTime(order.getCreateTime())
                .updateTime(order.getUpdateTime())
                .build();
    }
}
