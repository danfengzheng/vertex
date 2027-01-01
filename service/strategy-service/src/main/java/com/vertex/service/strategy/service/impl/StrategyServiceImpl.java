package com.vertex.service.strategy.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.vertex.api.strategy.IStrategyService;
import com.vertex.api.trading.IExchangeAccountService;
import com.vertex.api.trading.IPositionService;
import com.vertex.api.trading.ITargetStopService;
import com.vertex.common.core.context.UserContext;
import com.vertex.common.core.exception.BizException;
import com.vertex.common.core.GlobalError;
import com.vertex.common.core.page.PageResult;
import com.vertex.model.dto.strategy.FilterCondition;
import com.vertex.model.dto.strategy.StrategyCreateDTO;
import com.vertex.model.dto.strategy.StrategyIndicatorConfig;
import com.vertex.model.dto.strategy.StrategyQueryDTO;
import com.vertex.model.dto.strategy.StrategyUpdateDTO;
import com.vertex.model.entity.strategy.IndicatorType;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.entity.strategy.CapitalBase;
import com.vertex.model.entity.strategy.Strategy;
import com.vertex.model.entity.strategy.StrategyType;
import com.vertex.model.entity.strategy.StrategyTp;
import com.vertex.model.entity.strategy.TargetRebalance;
import com.vertex.model.entity.strategy.TargetState;
import com.vertex.model.entity.trading.ExecutionMode;
import com.vertex.model.entity.trading.PositionMode;
import com.vertex.model.entity.trading.PositionSizing;
import com.vertex.model.entity.trading.MarketType;
import com.vertex.model.entity.trading.TradeMode;
import com.vertex.model.vo.strategy.StrategyUpdateResultVO;
import com.vertex.model.vo.strategy.StrategyVO;
import com.vertex.model.vo.trading.ExchangeAccountVO;
import com.vertex.service.quote.source.QuoteDataSource;
import com.vertex.service.strategy.config.TargetLiveProperties;
import com.vertex.service.strategy.mapper.OrderRefMapper;
import com.vertex.service.strategy.mapper.StrategyMapper;
import com.vertex.service.strategy.mapper.StrategyTpMapper;
import com.vertex.service.strategy.mapper.TargetRebalanceRefMapper;
import com.vertex.service.strategy.mapper.TargetStateRefMapper;
import com.vertex.service.strategy.service.StrategyDataWarmupService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.*;

/**
 * 策略服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StrategyServiceImpl implements IStrategyService {

    /** 交易设置表的覆盖值；未部署时全部用 yaml */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.vertex.api.config.ITradingConfig tradingConfig = com.vertex.api.config.ITradingConfig.YAML_ONLY;

    private final StrategyMapper strategyMapper;
    private final List<QuoteDataSource> dataSources;
    private final StrategyDataWarmupService dataWarmupService;
    /** 交易模块可能未启用，按需获取 */
    private final ObjectProvider<IPositionService> positionService;
    /** 交易所账户服务：校验 TARGET 策略关联的是合约账户时使用（交易模块未启用时取不到） */
    private final ObjectProvider<IExchangeAccountService> accountServiceProvider;
    /** TARGET 实盘开关（与 order-service 的 vertex.trading.target-live-enabled 同源） */
    private final TargetLiveProperties targetLiveProperties;
    /** 只读引用（本模块不写这些表）：用于删除/切换模式前的“是否有状态/调仓/订单”校验 */
    private final TargetStateRefMapper targetStateRefMapper;
    private final TargetRebalanceRefMapper targetRebalanceRefMapper;
    private final OrderRefMapper orderRefMapper;

    @Override
    public Long create(StrategyCreateDTO dto) {
        // 名称唯一校验
        LambdaQueryWrapper<Strategy> nameCheck = new LambdaQueryWrapper<Strategy>()
                .eq(Strategy::getName, dto.getName())
                .eq(Strategy::getDeleted, 0);
        if (strategyMapper.selectCount(nameCheck) > 0) {
            throw new BizException(GlobalError.STRATEGY_ALREADY_EXISTS);
        }

        StrategyType strategyType = StrategyType.normalize(dto.getStrategyType());
        if (strategyType == StrategyType.SIGNAL
                && (dto.getIndicatorConfigs() == null || dto.getIndicatorConfigs().isEmpty())) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(), "指标配置不能为空");
        }

        Strategy strategy = new Strategy();
        strategy.setName(dto.getName());
        strategy.setDescription(dto.getDescription());
        strategy.setExchange(dto.getExchange());
        strategy.setSymbol(dto.getSymbol());
        strategy.setInterval(dto.getInterval());
        strategy.setStrategyType(strategyType);
        // TARGET 策略不使用指标，indicator_configs 固定存 []
        strategy.setIndicatorConfigs(strategyType == StrategyType.TARGET
                ? "[]" : JSON.toJSONString(dto.getIndicatorConfigs()));
        // TARGET 按杠杆计算数量；SIGNAL 策略保持原样（创建时不读取这两个字段）
        if (strategyType == StrategyType.TARGET) {
            strategy.setLeverage(dto.getLeverage());
            strategy.setMarginType(dto.getMarginType());
        }
        strategy.setExitIndicatorConfigs(dto.getExitIndicatorConfigs() != null && !dto.getExitIndicatorConfigs().isEmpty()
                ? JSON.toJSONString(dto.getExitIndicatorConfigs()) : null);
        strategy.setMaxHoldingBars(dto.getMaxHoldingBars());
        strategy.setEnabled(0); // 默认禁用
        // 交易配置
        strategy.setAutoTrade(dto.getAutoTrade());
        strategy.setMinSignalStrength(dto.getMinSignalStrength());
        strategy.setTradeMode(dto.getTradeMode());
        strategy.setExecutionMode(dto.getExecutionMode());
        strategy.setAccountId(dto.getAccountId());
        strategy.setPositionSizing(dto.getPositionSizing());
        strategy.setCapitalBase(CapitalBase.normalize(dto.getCapitalBase()));
        strategy.setTradeQuantity(dto.getTradeQuantity());
        strategy.setPositionRatio(dto.getPositionRatio());
        strategy.setInitialCapital(dto.getInitialCapital());
        strategy.setStopLossPct(dto.getStopLossPct());
        strategy.setTakeProfitPct(dto.getTakeProfitPct());
        strategy.setFeeRate(dto.getFeeRate());
        strategy.setAtrStopMultiplier(dto.getAtrStopMultiplier());
        strategy.setAtrTakeProfitMultiplier(dto.getAtrTakeProfitMultiplier());
        strategy.setInitialStopMultiplier(dto.getInitialStopMultiplier());
        strategy.setBreakevenActivationMultiplier(dto.getBreakevenActivationMultiplier());
        strategy.setTrailingActivationMultiplier(dto.getTrailingActivationMultiplier());
        strategy.setTrailingDistanceMultiplier(dto.getTrailingDistanceMultiplier());
        strategy.setAtrInterval(dto.getAtrInterval());
        strategy.setTrailingDropPct(dto.getTrailingDropPct());
        strategy.setSuperTrendSlOffsetPct(dto.getSuperTrendSlOffsetPct());
        strategy.setExitOnOppositeVoteRatio(dto.getExitOnOppositeVoteRatio());
        strategy.setPauseOnStopLoss(dto.getPauseOnStopLoss() != null && dto.getPauseOnStopLoss() ? 1 : 0);
        // EMA_TRAIL 动态止损（4 参数）
        strategy.setEmaTrailPeriod(dto.getEmaTrailPeriod());
        strategy.setEmaTrailLookback(dto.getEmaTrailLookback());
        strategy.setEmaTrailBufferPct(dto.getEmaTrailBufferPct());
        strategy.setEmaTrailingEnabled(dto.getEmaTrailingEnabled());
        // 分阶段止盈（固定3档）
        strategy.setTakeProfitPct1(dto.getTakeProfitPct1());
        strategy.setTakeProfitSize1(dto.getTakeProfitSize1());
        strategy.setTakeProfitPct2(dto.getTakeProfitPct2());
        strategy.setTakeProfitSize2(dto.getTakeProfitSize2());
        strategy.setTakeProfitPct3(dto.getTakeProfitPct3());
        strategy.setTakeProfitSize3(dto.getTakeProfitSize3());
        strategy.setMoveStopToBreakevenAfterStage(dto.getMoveStopToBreakevenAfterStage());
        validateStagedTakeProfit(strategy);
        if (strategyType == StrategyType.TARGET) {
            normalizeTargetDefaults(strategy);
            validateTargetStrategy(strategy);
        }
        validateTpMaker(strategy, dto.getTpMakerEnabled(), dto.getTpMakerFeeRate());
        strategyMapper.insert(strategy);
        saveTpMaker(strategy.getId(), dto.getTpMakerEnabled(), dto.getTpMakerFeeRate());
        return strategy.getId();
    }

    /** 交易模块提供；改 TARGET 止损比例时同步已有持仓（用字段注入，交易模块缺席时为 null） */
    @Autowired(required = false)
    private ITargetStopService targetStopService;

    @Override
    public StrategyUpdateResultVO update(StrategyUpdateDTO dto) {
        Strategy strategy = strategyMapper.selectById(dto.getId());
        if (strategy == null) {
            throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
        }

        // 如果更新了名称，校验唯一性
        if (StringUtils.hasText(dto.getName()) && !dto.getName().equals(strategy.getName())) {
            LambdaQueryWrapper<Strategy> nameCheck = new LambdaQueryWrapper<Strategy>()
                    .eq(Strategy::getName, dto.getName())
                    .ne(Strategy::getId, dto.getId())
                    .eq(Strategy::getDeleted, 0);
            if (strategyMapper.selectCount(nameCheck) > 0) {
                throw new BizException(GlobalError.STRATEGY_ALREADY_EXISTS);
            }
            strategy.setName(dto.getName());
        }

        rejectIfTradingTargetChangedWithOpenPosition(strategy, dto);
        rejectIfLeverageChangedWithUnconfirmedOrder(strategy, dto);
        // 必须在改字段之前判断
        boolean conflictFieldsChanged = changesConflictFields(strategy, dto);

        // TARGET 已有状态/调仓记录/订单时，禁止在 PAPER 与 LIVE 之间切换
        // 有过状态或调仓记录的，即使类型被改来改去也不能切换
        if (dto.getExecutionMode() != null
                && dto.getExecutionMode() != strategy.getExecutionMode()
                && (StrategyType.isTarget(strategy.getStrategyType())
                        ? hasTargetHistory(strategy.getId()) : hasTargetRecords(strategy.getId()))) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                    "该 TARGET 策略已有状态、调仓记录或订单，不能在模拟盘和实盘之间切换，请复制一个新策略");
        }

        // 策略类型：传 null 不修改。改成 TARGET 后指标配置固定为 []；改回 SIGNAL 必须同时给出指标配置
        StrategyType newType = dto.getStrategyType() != null
                ? dto.getStrategyType() : StrategyType.normalize(strategy.getStrategyType());
        if (newType == StrategyType.SIGNAL && StrategyType.isTarget(strategy.getStrategyType())
                && (dto.getIndicatorConfigs() == null || dto.getIndicatorConfigs().isEmpty())) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(), "改回 SIGNAL 策略时指标配置不能为空");
        }
        boolean wasTarget = StrategyType.isTarget(strategy.getStrategyType());
        strategy.setStrategyType(newType);
        if (dto.getDescription() != null) strategy.setDescription(dto.getDescription());
        if (dto.getExchange() != null) strategy.setExchange(dto.getExchange());
        if (dto.getSymbol() != null) strategy.setSymbol(dto.getSymbol());
        if (dto.getInterval() != null) strategy.setInterval(dto.getInterval());
        if (newType == StrategyType.TARGET) {
            strategy.setIndicatorConfigs("[]");
        } else if (dto.getIndicatorConfigs() != null && !dto.getIndicatorConfigs().isEmpty()) {
            strategy.setIndicatorConfigs(JSON.toJSONString(dto.getIndicatorConfigs()));
        }
        // 交易配置
        if (dto.getAutoTrade() != null) strategy.setAutoTrade(dto.getAutoTrade());
        if (dto.getTradeMode() != null) strategy.setTradeMode(dto.getTradeMode());
        if (dto.getExecutionMode() != null) strategy.setExecutionMode(dto.getExecutionMode());
        if (dto.getAccountId() != null) strategy.setAccountId(dto.getAccountId());
        if (dto.getPositionSizing() != null) strategy.setPositionSizing(dto.getPositionSizing());
        if (dto.getCapitalBase() != null) strategy.setCapitalBase(dto.getCapitalBase());
        if (dto.getTradeQuantity() != null) strategy.setTradeQuantity(dto.getTradeQuantity());
        if (dto.getPositionRatio() != null) strategy.setPositionRatio(dto.getPositionRatio());
        if (dto.getInitialCapital() != null) strategy.setInitialCapital(dto.getInitialCapital());
        // 合约配置
        if (dto.getLeverage() != null) strategy.setLeverage(dto.getLeverage());
        if (dto.getMarginType() != null) strategy.setMarginType(dto.getMarginType());
        // 以下字段允许清空（前端明确发送 null 时置空数据库中的值）
        strategy.setMinSignalStrength(dto.getMinSignalStrength());
        strategy.setStopLossPct(dto.getStopLossPct());
        strategy.setTakeProfitPct(dto.getTakeProfitPct());
        strategy.setFeeRate(dto.getFeeRate());
        strategy.setAtrStopMultiplier(dto.getAtrStopMultiplier());
        strategy.setAtrTakeProfitMultiplier(dto.getAtrTakeProfitMultiplier());
        strategy.setInitialStopMultiplier(dto.getInitialStopMultiplier());
        strategy.setBreakevenActivationMultiplier(dto.getBreakevenActivationMultiplier());
        strategy.setTrailingActivationMultiplier(dto.getTrailingActivationMultiplier());
        strategy.setTrailingDistanceMultiplier(dto.getTrailingDistanceMultiplier());
        strategy.setAtrInterval(dto.getAtrInterval());
        strategy.setTrailingDropPct(dto.getTrailingDropPct());
        strategy.setSuperTrendSlOffsetPct(dto.getSuperTrendSlOffsetPct());
        strategy.setExitOnOppositeVoteRatio(dto.getExitOnOppositeVoteRatio());
        if (dto.getPauseOnStopLoss() != null) {
            strategy.setPauseOnStopLoss(dto.getPauseOnStopLoss() ? 1 : 0);
            // 关闭止损熔断时同步清除暂停状态，否则已在暂停期内的策略仍无法开仓
            if (!dto.getPauseOnStopLoss()) {
                strategy.setTradingPausedUntil(null);
            }
        }
        // 出场配置：传 null=不改；传空列表=清除；传非空列表=更新
        if (dto.getExitIndicatorConfigs() != null) {
            strategy.setExitIndicatorConfigs(dto.getExitIndicatorConfigs().isEmpty()
                    ? null : JSON.toJSONString(dto.getExitIndicatorConfigs()));
        }
        strategy.setMaxHoldingBars(dto.getMaxHoldingBars());

        // 分阶段止盈字段允许清空（传 null 即清除）
        strategy.setTakeProfitPct1(dto.getTakeProfitPct1());
        strategy.setTakeProfitSize1(dto.getTakeProfitSize1());
        strategy.setTakeProfitPct2(dto.getTakeProfitPct2());
        strategy.setTakeProfitSize2(dto.getTakeProfitSize2());
        strategy.setTakeProfitPct3(dto.getTakeProfitPct3());
        strategy.setTakeProfitSize3(dto.getTakeProfitSize3());
        strategy.setMoveStopToBreakevenAfterStage(dto.getMoveStopToBreakevenAfterStage());
        validateStagedTakeProfit(strategy);

        // EMA_TRAIL 动态止损（4 参数）—— 与 create/copy 保持一致，允许 UPDATE 修改
        strategy.setEmaTrailPeriod(dto.getEmaTrailPeriod());
        strategy.setEmaTrailLookback(dto.getEmaTrailLookback());
        strategy.setEmaTrailBufferPct(dto.getEmaTrailBufferPct());
        strategy.setEmaTrailingEnabled(dto.getEmaTrailingEnabled());

        boolean liveEnabled = Integer.valueOf(1).equals(strategy.getEnabled())
                && strategy.getExecutionMode() == ExecutionMode.LIVE;
        if (newType == StrategyType.TARGET) {
            normalizeTargetDefaults(strategy);
            // TARGET 的全部约束按修改后的配置重新校验（含 LIVE 要求 USDM/USDT）
            validateTargetStrategy(strategy);
            // 已启用的实盘策略被「修改」改杠杆/保证金/账户/交易对/改成 LIVE 时，不能绕过启用校验
            if (liveEnabled) {
                // 只改止损等字段时不因已停用策略的持仓而拦截
                validateLiveConflicts(strategy, conflictFieldsChanged || !wasTarget);
            }
        } else if (liveEnabled && conflictFieldsChanged) {
            validateLiveConflicts(strategy, true);
        }

        validateTpMaker(strategy, dto.getTpMakerEnabled(), dto.getTpMakerFeeRate());

        // SIGNAL 的止损比例只对新开仓生效，不动已有持仓
        if (newType == StrategyType.TARGET && wasTarget && targetStopService != null) {
            return targetStopService.saveWithStop(strategy.getId(), strategy.getStopLossPct(),
                    Boolean.TRUE.equals(dto.getConfirmStopTrigger()), () -> strategyMapper.updateById(strategy));
        }
        strategyMapper.updateById(strategy);
        saveTpMaker(strategy.getId(), dto.getTpMakerEnabled(), dto.getTpMakerFeeRate());
        return new StrategyUpdateResultVO();
    }

    /** 持仓按账户、交易所、交易对查找；持仓期间修改这些字段会让旧仓失去策略管理 */
    private void rejectIfTradingTargetChangedWithOpenPosition(Strategy current, StrategyUpdateDTO dto) {
        boolean typeChanged = isChanged(StrategyType.normalize(current.getStrategyType()), dto.getStrategyType());
        boolean changed = typeChanged
                || isChanged(current.getExecutionMode(), dto.getExecutionMode())
                || isChanged(current.getAccountId(), dto.getAccountId())
                || isChanged(current.getExchange(), dto.getExchange())
                || isChanged(current.getSymbol(), dto.getSymbol());
        if (!changed) return;
        IPositionService service = positionService.getIfAvailable();
        boolean hasPosition = service != null && service.hasOpenPosition(current.getId());
        // TARGET 拦所有未确认订单；SIGNAL 除持仓外只拦未确认的现货实盘单
        boolean hasUnconfirmed = StrategyType.isTarget(current.getStrategyType())
                ? hasUnconfirmedOrder(current.getId()) : hasUnconfirmedSpotOrder(current.getId());
        if (hasPosition || hasUnconfirmed) {
            if (typeChanged) {
                throw new BizException(GlobalError.STRATEGY_HAS_OPEN_POSITION.getCode(),
                        "策略有未平仓持仓或未确认订单，不能修改策略类型，请先平仓");
            }
            throw new BizException(GlobalError.STRATEGY_HAS_OPEN_POSITION);
        }
    }

    /** 挂单或结果未知的订单是按原杠杆/保证金模式下的，入账时读策略当前值 */
    private void rejectIfLeverageChangedWithUnconfirmedOrder(Strategy current, StrategyUpdateDTO dto) {
        if (changesLeverageOrMargin(current, dto) && hasUnconfirmedContractOrder(current.getId())) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                    "策略有未确认的实盘合约订单，暂不能修改杠杆和保证金模式");
        }
    }

    private boolean hasUnconfirmedContractOrder(Long strategyId) {
        Long orders = orderRefMapper.selectCount(new LambdaQueryWrapper<com.vertex.model.entity.trading.Order>()
                .eq(com.vertex.model.entity.trading.Order::getStrategyId, strategyId)
                .eq(com.vertex.model.entity.trading.Order::getStatus, com.vertex.model.entity.trading.OrderStatus.SUBMITTED)
                .eq(com.vertex.model.entity.trading.Order::getTradeMode, ExecutionMode.LIVE)
                .ne(com.vertex.model.entity.trading.Order::getMarketType, MarketType.SPOT)
                .eq(com.vertex.model.entity.trading.Order::getDeleted, 0));
        return orders != null && orders > 0;
    }

    /** 带 vxs 订单号的现货实盘单；更早的现货单没有订单号、无法核实，不拦 */
    private boolean hasUnconfirmedSpotOrder(Long strategyId) {
        Long orders = orderRefMapper.selectCount(new LambdaQueryWrapper<com.vertex.model.entity.trading.Order>()
                .eq(com.vertex.model.entity.trading.Order::getStrategyId, strategyId)
                .eq(com.vertex.model.entity.trading.Order::getStatus, com.vertex.model.entity.trading.OrderStatus.SUBMITTED)
                .eq(com.vertex.model.entity.trading.Order::getTradeMode, ExecutionMode.LIVE)
                .likeRight(com.vertex.model.entity.trading.Order::getClientOrderId, "vxs")
                .eq(com.vertex.model.entity.trading.Order::getDeleted, 0));
        return orders != null && orders > 0;
    }

    /** DTO 字段为 null 表示不修改 */
    private static boolean isChanged(Object current, Object updated) {
        return updated != null && !updated.equals(current);
    }

    @Override
    public void delete(Long id) {
        Strategy strategy = strategyMapper.selectById(id);
        if (strategy == null) {
            throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
        }
        // 删除限制只对 TARGET 生效（SIGNAL 删除保持原样）
        if (StrategyType.isTarget(strategy.getStrategyType())) {
            IPositionService posService = positionService.getIfAvailable();
            if ((posService != null && posService.hasOpenPosition(id)) || hasUnconfirmedOrder(id)) {
                throw new BizException(GlobalError.STRATEGY_HAS_OPEN_POSITION.getCode(),
                        "策略有未平仓持仓或未确认订单，不能删除");
            }
        } else if (hasUnconfirmedContractOrder(id)) {
            throw new BizException(GlobalError.STRATEGY_HAS_OPEN_POSITION.getCode(),
                    "策略有未确认的实盘合约订单，成交入账时需要按策略设置止损，暂不能删除");
        } else if (hasUnconfirmedSpotOrder(id)) {
            throw new BizException(GlobalError.STRATEGY_HAS_OPEN_POSITION.getCode(),
                    "策略有未确认的现货实盘订单，暂不能删除");
        }
        // 软删除前先重命名，释放 uk_name(name, deleted) 中的名称占用。
        // 若不重命名：create → delete → create(同名) → delete(同名) 时，
        // 两条记录的 (name, deleted=1) 组合相同，第二次 deleteById 会触发唯一键冲突。
        strategy.setName(strategy.getName() + "_del_" + id);
        strategyMapper.updateById(strategy);
        strategyMapper.deleteById(id);
    }

    @Override
    public Long copy(Long id) {
        Strategy source = strategyMapper.selectById(id);
        if (source == null) {
            throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
        }

        // 生成不重名的副本名称：原名 (副本)、原名 (副本2)、原名 (副本3) …
        String baseName = source.getName() + " (副本)";
        String copyName = baseName;
        int counter = 2;
        while (strategyMapper.selectCount(new LambdaQueryWrapper<Strategy>()
                .eq(Strategy::getName, copyName)
                .eq(Strategy::getDeleted, 0)) > 0) {
            copyName = baseName + counter++;
        }

        // 逐字段复制，确保所有配置完整保留
        Strategy copy = new Strategy();
        copy.setName(copyName);
        copy.setDescription(source.getDescription());
        copy.setExchange(source.getExchange());
        copy.setSymbol(source.getSymbol());
        copy.setInterval(source.getInterval());
        copy.setStrategyType(StrategyType.normalize(source.getStrategyType()));
        copy.setIndicatorConfigs(source.getIndicatorConfigs());
        copy.setExitIndicatorConfigs(source.getExitIndicatorConfigs());
        copy.setMaxHoldingBars(source.getMaxHoldingBars());
        copy.setEnabled(0); // 副本默认禁用，需用户确认后再启用

        // 交易配置
        copy.setAutoTrade(source.getAutoTrade());
        copy.setMinSignalStrength(source.getMinSignalStrength());
        copy.setTradeMode(source.getTradeMode());
        // TARGET 副本固定为 PAPER 且未启用（enabled 已在上面置 0）
        copy.setExecutionMode(StrategyType.isTarget(copy.getStrategyType())
                ? ExecutionMode.PAPER : source.getExecutionMode());
        copy.setAccountId(source.getAccountId());
        copy.setPositionSizing(source.getPositionSizing());
        copy.setCapitalBase(CapitalBase.normalize(source.getCapitalBase()));
        copy.setTradeQuantity(source.getTradeQuantity());
        copy.setPositionRatio(source.getPositionRatio());
        copy.setInitialCapital(source.getInitialCapital());
        copy.setStopLossPct(source.getStopLossPct());
        copy.setTakeProfitPct(source.getTakeProfitPct());
        copy.setFeeRate(source.getFeeRate());

        // 合约配置
        copy.setLeverage(source.getLeverage());
        copy.setMarginType(source.getMarginType());

        // ATR 止损止盈
        copy.setAtrStopMultiplier(source.getAtrStopMultiplier());
        copy.setAtrTakeProfitMultiplier(source.getAtrTakeProfitMultiplier());

        // 移动ATR止损
        copy.setInitialStopMultiplier(source.getInitialStopMultiplier());
        copy.setBreakevenActivationMultiplier(source.getBreakevenActivationMultiplier());
        copy.setTrailingActivationMultiplier(source.getTrailingActivationMultiplier());
        copy.setTrailingDistanceMultiplier(source.getTrailingDistanceMultiplier());
        copy.setAtrInterval(source.getAtrInterval());
        copy.setTrailingDropPct(source.getTrailingDropPct());
        copy.setSuperTrendSlOffsetPct(source.getSuperTrendSlOffsetPct());
        copy.setExitOnOppositeVoteRatio(source.getExitOnOppositeVoteRatio());
        copy.setPauseOnStopLoss(source.getPauseOnStopLoss());
        // 分阶段止盈
        copy.setTakeProfitPct1(source.getTakeProfitPct1());
        copy.setTakeProfitSize1(source.getTakeProfitSize1());
        copy.setTakeProfitPct2(source.getTakeProfitPct2());
        copy.setTakeProfitSize2(source.getTakeProfitSize2());
        copy.setTakeProfitPct3(source.getTakeProfitPct3());
        copy.setTakeProfitSize3(source.getTakeProfitSize3());
        copy.setMoveStopToBreakevenAfterStage(source.getMoveStopToBreakevenAfterStage());
        // EMA_TRAIL 动态止损
        copy.setEmaTrailPeriod(source.getEmaTrailPeriod());
        copy.setEmaTrailLookback(source.getEmaTrailLookback());
        copy.setEmaTrailBufferPct(source.getEmaTrailBufferPct());
        copy.setEmaTrailingEnabled(source.getEmaTrailingEnabled());
        // tradingPausedUntil 不复制：副本是新策略，不继承暂停状态

        strategyMapper.insert(copy);
        log.info("策略复制成功: 源={} → 副本={} (id={})", source.getName(), copyName, copy.getId());
        return copy.getId();
    }

    @Override
    public StrategyVO getById(Long id) {
        Strategy strategy = strategyMapper.selectById(id);
        if (strategy == null) {
            throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
        }
        // 数据权限：非管理员只能查看自己的策略
        if (!UserContext.isAdmin()) {
            Long currentUserId = UserContext.getUserId();
            if (currentUserId != null && !currentUserId.equals(strategy.getCreateBy())) {
                throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
            }
        }
        return toVO(strategy);
    }

    @Override
    public PageResult<StrategyVO> page(StrategyQueryDTO query) {
        boolean isAdmin = UserContext.isAdmin();
        Long currentUserId = UserContext.getUserId();
        LambdaQueryWrapper<Strategy> wrapper = new LambdaQueryWrapper<Strategy>()
                .like(StringUtils.hasText(query.getName()), Strategy::getName, query.getName())
                .eq(StringUtils.hasText(query.getExchange()), Strategy::getExchange, query.getExchange())
                .eq(StringUtils.hasText(query.getSymbol()), Strategy::getSymbol, query.getSymbol())
                .eq(query.getEnabled() != null, Strategy::getEnabled, query.getEnabled())
                .eq(!isAdmin && currentUserId != null, Strategy::getCreateBy, currentUserId)
                .orderByDesc(Strategy::getCreateTime);

        Page<Strategy> page = strategyMapper.selectPage(
                new Page<>(query.getPageNum(), query.getPageSize()), wrapper);

        List<StrategyVO> records = page.getRecords().stream()
                .map(this::toVO)
                .toList();

        return PageResult.of(page.getTotal(), records);
    }

    @Override
    public void enable(Long id) {
        Strategy strategy = strategyMapper.selectById(id);
        if (strategy == null) {
            throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
        }
        if (StrategyType.isTarget(strategy.getStrategyType())) {
            // 启用前再校验一次（包括 TARGET 不允许 LIVE、LIVE 要求双向持仓和两腿一致）
            validateTargetStrategy(strategy);
        }
        validateLiveConflicts(strategy, true);
        strategy.setEnabled(1);
        strategyMapper.updateById(strategy);

        // 订阅之前就把要预热的周期标记为“补数中”，订阅后到预热完成前的收盘事件会延后评估
        try (StrategyDataWarmupService.WarmupHold hold = dataWarmupService.hold(strategy)) {
            // 自动连接数据源并订阅行情
            autoSubscribe(strategy);

            // 检查历史K线数据是否充足，不足则自动补全
            try {
                int backfilled = dataWarmupService.warmup(strategy, hold);
                if (backfilled > 0) {
                    log.info("[Enable] Strategy '{}' data warmup: {} K-lines backfilled.",
                            strategy.getName(), backfilled);
                }
            } catch (Exception e) {
                log.error("[Enable] Data warmup failed for strategy '{}': {}",
                        strategy.getName(), e.getMessage(), e);
            }
        }
    }

    /**
     * 启用策略时自动确保数据源已连接，并订阅对应交易对和所有用到的周期。
     * 遍历所有指标配置，收集所有需要的 K线周期，逐一检查并订阅。
     */
    private void autoSubscribe(Strategy strategy) {
        try {
            QuoteDataSource ds = dataSources.stream()
                    .filter(d -> strategy.getExchange().equalsIgnoreCase(d.exchangeCode()))
                    .findFirst()
                    .orElse(null);
            if (ds == null) {
                log.warn("[AutoSubscribe] No data source found for exchange: {}", strategy.getExchange());
                return;
            }

            // 1. 如果未连接，自动启动
            if (!ds.isConnected()) {
                log.info("[AutoSubscribe] Data source '{}' is not connected, starting...", ds.exchangeCode());
                try {
                    ds.start();
                } catch (Exception e) {
                    // 后台会继续重连；订阅照常登记，连上后由数据源统一订阅
                    log.error("[AutoSubscribe] Data source '{}' failed to start, registering subscriptions anyway: {}",
                            ds.exchangeCode(), e.getMessage());
                }
            }

            // 2. 收集策略所有用到的周期（含指标自定义周期）
            Set<KLineInterval> allIntervals = collectAllIntervals(strategy);

            // 3. 逐一订阅所需周期（直接调用，不跳过）
            // subscribeKline/subscribeTrade 内部已做 listener 去重，重复调用不会积累重复监听器；
            // 每次调用都会触发 scheduleBatchSubscribe() 把订阅重发给交易所，
            // 确保 WebSocket 重连后订阅状态与交易所保持同步。
            for (KLineInterval iv : allIntervals) {
                log.info("[AutoSubscribe] Subscribing {}:{} on {}",
                        strategy.getSymbol(), iv.getCode(), ds.exchangeCode());
                ds.subscribe(strategy.getSymbol(), iv);
            }
        } catch (Exception e) {
            // 自动订阅失败不阻塞策略启用
            log.error("[AutoSubscribe] Failed to auto-subscribe for strategy '{}': {}",
                    strategy.getName(), e.getMessage(), e);
        }
    }

    /** 收集策略所有用到的K线周期（含指标自定义周期，去重） */
    private Set<KLineInterval> collectAllIntervals(Strategy strategy) {
        Set<KLineInterval> intervals = new HashSet<>();
        intervals.add(strategy.getInterval()); // 始终包含默认周期
        if (StrategyType.isTarget(strategy.getStrategyType())) {
            // TARGET 策略只订阅 4h，没有指标周期
            return intervals;
        }
        List<StrategyIndicatorConfig> configs = JSON.parseArray(
                strategy.getIndicatorConfigs(), StrategyIndicatorConfig.class);
        if (configs != null) {
            for (StrategyIndicatorConfig c : configs) {
                intervals.add(c.getInterval() != null ? c.getInterval() : strategy.getInterval());
            }
        }
        return intervals;
    }

    @Override
    public void disable(Long id) {
        Strategy strategy = strategyMapper.selectById(id);
        if (strategy == null) {
            throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
        }
        strategy.setEnabled(0);
        strategyMapper.updateById(strategy);
    }

    @Override
    public void setAutoTrade(Long id, Integer autoTrade) {
        if (autoTrade == null || (autoTrade != 0 && autoTrade != 1)) {
            throw new BizException(GlobalError.PARAM_ERROR);
        }
        Strategy strategy = strategyMapper.selectById(id);
        if (strategy == null) {
            throw new BizException(GlobalError.STRATEGY_NOT_FOUND);
        }
        if (autoTrade == 1) {
            if (StrategyType.isTarget(strategy.getStrategyType())) {
                validateTargetStrategy(strategy);
            }
            validateLiveConflicts(strategy, true);
        }
        strategy.setAutoTrade(autoTrade);
        strategyMapper.updateById(strategy);
        log.info("[SetAutoTrade] strategy={} id={} autoTrade → {}",
                strategy.getName(), id, autoTrade);
    }

    @Override
    public int addDivergenceExitToRunningStrategies() {
        // 查询所有运行中的策略
        List<Strategy> running = strategyMapper.selectList(
                new LambdaQueryWrapper<Strategy>()
                        .eq(Strategy::getEnabled, 1)
                        .eq(Strategy::getDeleted, 0));

        if (running.isEmpty()) {
            log.info("[AddDivergence] 当前没有运行中的策略，跳过");
            return 0;
        }

        // 构造默认背离出场配置
        FilterCondition sellCond = new FilterCondition();
        sellCond.setField("bearishDivergence");
        sellCond.setOp("GTE");
        sellCond.setThreshold(1.0);

        StrategyIndicatorConfig divergenceConfig = new StrategyIndicatorConfig();
        divergenceConfig.setIndicatorType(IndicatorType.DIVERGENCE);
        divergenceConfig.setParams(Map.of("lookback", 20, "rsiPeriod", 14, "swingStrength", 2));
        divergenceConfig.setWeight(100);
        divergenceConfig.setSellConditions(List.of(sellCond));

        int updated = 0;
        for (Strategy strategy : running) {
            if (StrategyType.isTarget(strategy.getStrategyType())) {
                // TARGET 策略不使用出场指标
                log.info("[AddDivergence] 策略 '{}' (id={}) 是 TARGET 策略，跳过",
                        strategy.getName(), strategy.getId());
                continue;
            }
            // 解析现有出场指标配置
            List<StrategyIndicatorConfig> exitConfigs = strategy.getExitIndicatorConfigs() != null
                    ? new ArrayList<>(JSON.parseArray(strategy.getExitIndicatorConfigs(), StrategyIndicatorConfig.class))
                    : new ArrayList<>();

            // 检查是否已存在 DIVERGENCE 类型
            boolean alreadyExists = exitConfigs.stream()
                    .anyMatch(c -> IndicatorType.DIVERGENCE.equals(c.getIndicatorType()));
            if (alreadyExists) {
                log.info("[AddDivergence] 策略 '{}' (id={}) 已存在背离配置，跳过",
                        strategy.getName(), strategy.getId());
                continue;
            }

            // 追加背离配置并保存
            exitConfigs.add(divergenceConfig);
            strategy.setExitIndicatorConfigs(JSON.toJSONString(exitConfigs));
            strategyMapper.updateById(strategy);
            updated++;
            log.info("[AddDivergence] 策略 '{}' (id={}) 已追加背离出场配置",
                    strategy.getName(), strategy.getId());
        }

        log.info("[AddDivergence] 完成：共更新 {}/{} 个运行中策略", updated, running.size());
        return updated;
    }

    /**
     * 分阶段止盈配置校验（固定 3 档）。
     * <ul>
     *   <li>size1 > 0 即视为启用分阶段；启用时与移动 ATR 止损（initialStopMultiplier 等）互斥
     *       —— 保本钩子（moveStopToBreakevenAfterStage）与移动 ATR 的 stopLossStage 字段会争用。</li>
     *   <li>非零的 size 必须是连续前缀：合法 30/0/0、30/30/0、30/30/40；非法 30/0/40、0/30/40。</li>
     *   <li>每档 pct 必须 > 0 且与对应 size 同时配置。</li>
     *   <li>pct 必须递增（多空通用，方向在运行时区分）。</li>
     *   <li>Σ size 不能超过 100%；等于 100% 末档扫尾，小于 100% 末档留 runner。</li>
     *   <li>moveStopToBreakevenAfterStage ∈ {0, 1, 2, 3}，且不能超过已配置的最大档数。</li>
     * </ul>
     */
    private void validateStagedTakeProfit(Strategy s) {
        java.math.BigDecimal p1 = s.getTakeProfitPct1();
        java.math.BigDecimal s1 = s.getTakeProfitSize1();
        java.math.BigDecimal p2 = s.getTakeProfitPct2();
        java.math.BigDecimal s2 = s.getTakeProfitSize2();
        java.math.BigDecimal p3 = s.getTakeProfitPct3();
        java.math.BigDecimal s3 = s.getTakeProfitSize3();
        Integer beStage = s.getMoveStopToBreakevenAfterStage();

        boolean s1Set = isPositive(s1);
        boolean s2Set = isPositive(s2);
        boolean s3Set = isPositive(s3);

        // 未启用分阶段：保本钩子也不应配置
        if (!s1Set) {
            if (s2Set || s3Set) {
                throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                        "分阶段止盈未启用第1档（size1=0），不能配置后续档位");
            }
            if (beStage != null && beStage > 0) {
                throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                        "未启用分阶段止盈时不能配置保本上移");
            }
            return;
        }

        // 启用了第1档：pct1 必填且 > 0
        if (!isPositive(p1)) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                    "分阶段止盈第1档触发价百分比必须 > 0");
        }
        if (s2Set && !isPositive(p2)) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                    "分阶段止盈第2档触发价百分比必须 > 0");
        }
        if (s3Set && !isPositive(p3)) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                    "分阶段止盈第3档触发价百分比必须 > 0");
        }

        // 非零 size 必须是连续前缀
        if (s3Set && !s2Set) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                    "分阶段止盈第3档已配置但第2档为空，必须连续填写");
        }

        // pct 单调递增（多/空方向在运行时区分，配置层只保证数值递增）
        if (s2Set && p1.compareTo(p2) >= 0) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                    "分阶段止盈触发价必须递增：TP2 应大于 TP1");
        }
        if (s3Set && p2.compareTo(p3) >= 0) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                    "分阶段止盈触发价必须递增：TP3 应大于 TP2");
        }

        // Σ size ≤ 100
        java.math.BigDecimal total = s1;
        if (s2Set) total = total.add(s2);
        if (s3Set) total = total.add(s3);
        if (total.compareTo(java.math.BigDecimal.valueOf(100)) > 0) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                    "分阶段止盈各档累计平仓比例不能超过 100%，当前为 " + total + "%");
        }

        // 与移动 ATR 止损互斥（仅在配置了保本钩子时强约束，避免破坏现有 4 参数策略）
        boolean hasTrailingAtr = isPositive(s.getInitialStopMultiplier());
        if (hasTrailingAtr && beStage != null && beStage > 0) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                    "分阶段保本上移与移动 ATR 止损互斥，请二选一");
        }

        // 保本档数范围
        if (beStage != null && beStage > 0) {
            int maxStage = s3Set ? 3 : (s2Set ? 2 : 1);
            if (beStage > maxStage) {
                throw new BizException(GlobalError.PARAM_ERROR.getCode(),
                        "保本上移指定的档数（" + beStage + "）超过已配置的最大档数（" + maxStage + "）");
            }
        }
    }

    // ─── 止盈挂单开关（单独的表 stg_strategy_tp） ─────────

    /** 用字段注入：保持构造方法不变 */
    @Autowired(required = false)
    private StrategyTpMapper strategyTpMapper;

    private StrategyTp findTpMaker(Long strategyId) {
        if (strategyTpMapper == null || strategyId == null) return null;
        try {
            return strategyTpMapper.selectById(strategyId);
        } catch (org.springframework.jdbc.BadSqlGrammarException e) {
            return null; // 没执行 V57
        }
    }

    private void validateTpMaker(Strategy s, Boolean enabled, java.math.BigDecimal feeRate) {
        if (feeRate != null && (feeRate.signum() < 0 || feeRate.compareTo(new java.math.BigDecimal("0.01")) > 0)) {
            throw new BizException(GlobalError.PARAM_ERROR.getCode(), "挂单费率应在 0～0.01 之间");
        }
        if (!Boolean.TRUE.equals(enabled)) return;
        String error = null;
        if (StrategyType.isTarget(s.getStrategyType())) {
            error = "止盈挂单只支持信号类策略";
        } else if (s.getExecutionMode() != ExecutionMode.LIVE) {
            error = "止盈挂单暂不支持模拟盘";
        } else if (isPositive(s.getTakeProfitSize1())) {
            error = "止盈挂单不支持分阶段止盈";
        } else {
            IExchangeAccountService accounts = accountServiceProvider.getIfAvailable();
            ExchangeAccountVO account = accounts == null || s.getAccountId() == null
                    ? null : accounts.getById(s.getAccountId());
            if (account == null || account.getMarketType() != MarketType.USDM) {
                error = "止盈挂单需要关联 U 本位合约账户";
            }
        }
        if (error == null) {
            try {
                if (strategyTpMapper == null) error = "交易模块未启用";
                else strategyTpMapper.selectById(-1L);
            } catch (org.springframework.jdbc.BadSqlGrammarException e) {
                error = "请先执行 V57 脚本";
            }
        }
        if (error != null) throw new BizException(GlobalError.PARAM_ERROR.getCode(), error);
    }

    /** enabled、feeRate 为 null 表示不修改 */
    private void saveTpMaker(Long strategyId, Boolean enabled, java.math.BigDecimal feeRate) {
        if (enabled == null && feeRate == null) return;
        StrategyTp row = findTpMaker(strategyId);
        boolean exists = row != null;
        // 关着且没有记录过：不写库（没执行 V57 时照常保存策略）
        if (!exists && !Boolean.TRUE.equals(enabled)) return;
        if (!exists) {
            row = new StrategyTp();
            row.setStrategyId(strategyId);
            row.setEnabled(0);
            row.setMakerFeeRate(new java.math.BigDecimal("0.0002"));
        }
        if (enabled != null) {
            if (enabled && !Integer.valueOf(1).equals(row.getEnabled())) {
                row.setEnabledAtMs(System.currentTimeMillis());
            }
            row.setEnabled(enabled ? 1 : 0);
        }
        if (feeRate != null) row.setMakerFeeRate(feeRate);
        row.setUpdateTime(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
        if (exists) strategyTpMapper.updateById(row);
        else strategyTpMapper.insert(row);
    }

    private static boolean isPositive(java.math.BigDecimal v) {
        return v != null && v.compareTo(java.math.BigDecimal.ZERO) > 0;
    }

    private StrategyVO toVO(Strategy strategy) {
        StrategyVO vo = new StrategyVO();
        BeanUtil.copyProperties(strategy, vo, "indicatorConfigs", "exitIndicatorConfigs");
        // JSON 字符串 → List 反序列化
        vo.setIndicatorConfigs(
                JSON.parseArray(strategy.getIndicatorConfigs(), StrategyIndicatorConfig.class));
        vo.setExitIndicatorConfigs(
                JSON.parseArray(strategy.getExitIndicatorConfigs(), StrategyIndicatorConfig.class));
        vo.setMaxHoldingBars(strategy.getMaxHoldingBars());
        StrategyTp tpMaker = findTpMaker(strategy.getId());
        vo.setTpMakerEnabled(tpMaker != null && Integer.valueOf(1).equals(tpMaker.getEnabled()));
        vo.setTpMakerFeeRate(tpMaker == null ? null : tpMaker.getMakerFeeRate());
        // 历史数据没有 strategy_type，按 SIGNAL 返回
        vo.setStrategyType(StrategyType.normalize(strategy.getStrategyType()));
        return vo;
    }

    // ─── TARGET（4h 通道档位）策略校验 ───────────────────────────────

    /**
     * TARGET 策略入库前补齐列默认值带来的坑：
     * stg_strategy.ema_trailing_enabled 的数据库默认值是 1，MyBatis-Plus 插入会跳过 null 字段，
     * 于是新建的 TARGET 会被写成 1，随后“启用 / 改自动交易”时 validateTargetStrategy 读到 1 就拒绝。
     * 这里把 null 归一为 0（0 = 不启用 EMA 移动止损，校验允许）；显式传 1 仍然会被校验拒绝。SIGNAL 不受影响。
     */
    private void normalizeTargetDefaults(Strategy s) {
        if (s.getEmaTrailingEnabled() == null) {
            s.setEmaTrailingEnabled(0);
        }
    }

    /**
     * TARGET 策略的参数校验，创建、修改、启用、开启自动交易时都会调用：
     * 周期 H4、模拟盘、AUTO、PERCENT、合约账户、杠杆 &ge; 1、0 &lt; position_ratio &le; 1、止损 0～50；
     * 止盈、分阶段止盈、ATR/EMA/SuperTrend/峰值回撤止损、最大持仓根数、出场指标、止损后暂停必须为空或关闭。
     */
    private void validateTargetStrategy(Strategy s) {
        if (s.getInterval() != KLineInterval.H4) {
            throw targetParam("TARGET 策略的 K 线周期必须是 H4");
        }
        boolean live = s.getExecutionMode() == ExecutionMode.LIVE;
        if (s.getExecutionMode() != ExecutionMode.PAPER && !live) {
            throw targetParam("TARGET 策略的执行模式必须是 PAPER 或 LIVE");
        }
        if (live && !tradingConfig.current().targetLive(targetLiveProperties.isTargetLiveEnabled())) {
            // 开关关闭：LIVE 的 TARGET 仍然全部拒绝（与执行处的独立检查一致）
            throw targetParam("TARGET 策略只支持模拟盘（PAPER），不支持实盘（LIVE）");
        }
        if (s.getTradeMode() != TradeMode.AUTO) {
            throw targetParam("TARGET 策略的交易模式必须是 AUTO");
        }
        if (s.getPositionSizing() != PositionSizing.PERCENT) {
            throw targetParam("TARGET 策略的仓位计算模式必须是 PERCENT");
        }
        if (s.getAccountId() == null) {
            throw targetParam("TARGET 策略必须关联合约账户");
        }
        IExchangeAccountService accountService = accountServiceProvider == null
                ? null : accountServiceProvider.getIfAvailable();
        MarketType accountMarketType = null;
        if (accountService != null) {
            try {
                ExchangeAccountVO account = accountService.getById(s.getAccountId());
                accountMarketType = account == null ? null : account.getMarketType();
            } catch (BizException e) {
                throw targetParam("TARGET 策略关联的账户不存在或无权使用: " + e.getMessage());
            }
        }
        if (accountService == null) {
            throw targetParam("交易服务不可用，无法确认 TARGET 策略关联的是合约账户");
        }
        if (accountMarketType == null || !accountMarketType.isFutures()) {
            throw targetParam("TARGET 策略必须关联合约账户（USDM / COINM）");
        }
        if (live) {
            // 实盘 TARGET：USDM 账户 + 报价资产 USDT（慢腿用 USDT 计价）
            if (accountMarketType != MarketType.USDM) {
                throw targetParam("实盘 TARGET 策略必须关联 USDM 合约账户，不支持 COINM");
            }
            if (s.getSymbol() == null || !s.getSymbol().toUpperCase().endsWith("USDT")) {
                throw targetParam("实盘 TARGET 策略的报价资产必须是 USDT");
            }
        }
        if (s.getLeverage() == null || s.getLeverage() < 1) {
            throw targetParam("TARGET 策略的杠杆必须大于等于 1");
        }
        BigDecimal ratio = s.getPositionRatio();
        if (ratio == null || ratio.signum() <= 0 || ratio.compareTo(BigDecimal.ONE) > 0) {
            throw targetParam("TARGET 策略的仓位比例必须在 (0, 1] 之间");
        }
        BigDecimal stop = s.getStopLossPct();
        if (stop != null && (stop.signum() < 0 || stop.compareTo(new BigDecimal("50")) > 0)) {
            throw targetParam("TARGET 策略的止损比例必须在 0～50 之间（0 或不填表示关闭）");
        }
        requireOff("止盈", s.getTakeProfitPct());
        requireOff("分阶段止盈", s.getTakeProfitPct1(), s.getTakeProfitSize1(), s.getTakeProfitPct2(),
                s.getTakeProfitSize2(), s.getTakeProfitPct3(), s.getTakeProfitSize3());
        if (s.getMoveStopToBreakevenAfterStage() != null && s.getMoveStopToBreakevenAfterStage() > 0) {
            throw targetParam("TARGET 策略不能配置分阶段止盈的保本上移");
        }
        requireOff("ATR 止损", s.getAtrStopMultiplier());
        requireOff("ATR 止盈", s.getAtrTakeProfitMultiplier());
        requireOff("移动 ATR 止损", s.getInitialStopMultiplier(), s.getBreakevenActivationMultiplier(),
                s.getTrailingActivationMultiplier(), s.getTrailingDistanceMultiplier());
        requireOff("峰值回撤止损", s.getTrailingDropPct());
        requireOff("SuperTrend 止损", s.getSuperTrendSlOffsetPct());
        requireOff("EMA_TRAIL 止损", s.getEmaTrailBufferPct());
        if ((s.getEmaTrailPeriod() != null && s.getEmaTrailPeriod() > 0)
                || (s.getEmaTrailLookback() != null && s.getEmaTrailLookback() > 0)
                || (s.getEmaTrailingEnabled() != null && s.getEmaTrailingEnabled() != 0)) {
            throw targetParam("TARGET 策略不能启用 EMA_TRAIL 动态止损");
        }
        if (s.getMaxHoldingBars() != null && s.getMaxHoldingBars() > 0) {
            throw targetParam("TARGET 策略不能配置最大持仓 K 线根数");
        }
        String exitConfigs = s.getExitIndicatorConfigs();
        if (exitConfigs != null && !exitConfigs.isBlank() && !"[]".equals(exitConfigs.trim())) {
            throw targetParam("TARGET 策略不能配置出场指标");
        }
        requireOff("NEUTRAL 反向占比平仓", s.getExitOnOppositeVoteRatio());
        if (s.getPauseOnStopLoss() != null && s.getPauseOnStopLoss() != 0) {
            throw targetParam("TARGET 策略不能开启止损后暂停");
        }
    }

    /**
     * 实盘策略启用 / 开自动交易 / 修改前的冲突校验。
     * <p>
     * 币安按账户 + 交易对设置杠杆和保证金模式，同账户同交易对的合约实盘策略两者必须一致；
     * 账户还必须是双向持仓（单向持仓下反向仓位会互相抵消），不走缓存查询。
     * TARGET 即使没有其他策略也要求双向持仓；SIGNAL 只有存在其他策略时才检查。
     *
     * @param includeStopped 是否把“已停用但仍有未平仓实盘持仓”的策略算进来
     */
    private void validateLiveConflicts(Strategy s, boolean includeStopped) {
        if (s.getExecutionMode() != ExecutionMode.LIVE) {
            return;
        }
        boolean target = StrategyType.isTarget(s.getStrategyType());
        List<Strategy> others = otherLiveStrategies(s, includeStopped);
        if (!target && (others.isEmpty() || isSpotAccount(s.getAccountId()))) {
            return;
        }
        requireHedgeMode(s, others);
        for (Strategy other : others) {
            // 杠杆 null 与 1、保证金 null 与 ISOLATED 实际相同，比较前先归一
            boolean leverageSame = normalizeLeverage(other.getLeverage()) == normalizeLeverage(s.getLeverage());
            boolean marginSame = normalizeMargin(other.getMarginType()) == normalizeMargin(s.getMarginType());
            if (!leverageSame || !marginSame) {
                throw targetParam("与同账户同交易对的实盘策略 " + describe(other) + " 不一致：本策略 "
                        + settings(s) + "，对方 " + settings(other)
                        + "。币安按交易对设置杠杆和保证金模式，两者必须一致。请改成一致，" + howToRemove(other));
            }
        }
    }

    /** 同账户同交易对的其他实盘策略：已启用的，以及（按需）已停用但仍有未平仓实盘持仓的 */
    private List<Strategy> otherLiveStrategies(Strategy s, boolean includeStopped) {
        if (s.getAccountId() == null) {
            return List.of();
        }
        IPositionService positions = includeStopped ? positionService.getIfAvailable() : null;
        Set<Long> holders = positions == null
                ? Set.of() : positions.findStrategyIdsWithOpenLivePosition(s.getAccountId(), s.getSymbol());
        LambdaQueryWrapper<Strategy> query = new LambdaQueryWrapper<Strategy>()
                .eq(Strategy::getAccountId, s.getAccountId())
                .eq(Strategy::getSymbol, s.getSymbol())
                .eq(Strategy::getExecutionMode, ExecutionMode.LIVE)
                .eq(Strategy::getDeleted, 0)
                .ne(Strategy::getId, s.getId());
        if (holders.isEmpty()) {
            query.eq(Strategy::getEnabled, 1);
        } else {
            query.and(w -> w.eq(Strategy::getEnabled, 1).or().in(Strategy::getId, holders));
        }
        return strategyMapper.selectList(query);
    }

    /** 查不到账户类型时按合约处理，交给持仓模式查询决定 */
    private boolean isSpotAccount(Long accountId) {
        IExchangeAccountService accountService = accountServiceProvider == null
                ? null : accountServiceProvider.getIfAvailable();
        if (accountService == null) return false;
        try {
            ExchangeAccountVO account = accountService.getById(accountId);
            return account != null && account.getMarketType() == MarketType.SPOT;
        } catch (BizException e) {
            return false;
        }
    }

    private void requireHedgeMode(Strategy s, List<Strategy> others) {
        IExchangeAccountService accountService = accountServiceProvider == null
                ? null : accountServiceProvider.getIfAvailable();
        if (accountService == null) {
            throw targetParam("交易服务不可用，无法确认账户持仓模式");
        }
        PositionMode mode = accountService.getPositionMode(s.getAccountId());
        if (mode == PositionMode.ONE_WAY) {
            if (others.isEmpty()) {
                throw targetParam("启用实盘 TARGET 前账户必须是双向持仓，请到币安把该账户切换为双向持仓模式");
            }
            throw targetParam("同账户同交易对还有实盘策略 " + describe(others.get(0))
                    + "，账户必须是双向持仓（单向持仓下两个策略的仓位会互相抵消）。请到币安把该账户切换为双向持仓模式，"
                    + howToRemove(others.get(0)));
        }
        if (mode != PositionMode.HEDGE) {
            throw targetParam("无法查询账户持仓模式，未通过检查。请检查该账户的 API 密钥是否有效、"
                    + "是否开启合约权限（含 IP 白名单），以及服务器到币安的网络");
        }
    }

    private static String describe(Strategy other) {
        return "[" + other.getName() + "]"
                + (Integer.valueOf(1).equals(other.getEnabled()) ? "" : "（已停用但有未平仓持仓）");
    }

    private static String howToRemove(Strategy other) {
        return Integer.valueOf(1).equals(other.getEnabled())
                ? "或先停用 [" + other.getName() + "] 并平掉它的持仓" : "或先平掉 [" + other.getName() + "] 的持仓";
    }

    private static String settings(Strategy s) {
        return "杠杆 " + normalizeLeverage(s.getLeverage()) + "、"
                + (normalizeMargin(s.getMarginType()) == com.vertex.model.entity.trading.MarginType.CROSS ? "全仓" : "逐仓");
    }

    /** 编辑里改了会影响冲突判断的内容：杠杆、保证金模式、账户、交易对、改成实盘、打开自动交易 */
    private static boolean changesConflictFields(Strategy current, StrategyUpdateDTO dto) {
        return changesLeverageOrMargin(current, dto)
                || isChanged(current.getAccountId(), dto.getAccountId())
                || isChanged(current.getSymbol(), dto.getSymbol())
                || (dto.getExecutionMode() == ExecutionMode.LIVE && current.getExecutionMode() != ExecutionMode.LIVE)
                || (Integer.valueOf(1).equals(dto.getAutoTrade()) && !Integer.valueOf(1).equals(current.getAutoTrade()));
    }

    private static boolean changesLeverageOrMargin(Strategy current, StrategyUpdateDTO dto) {
        return (dto.getLeverage() != null
                && normalizeLeverage(dto.getLeverage()) != normalizeLeverage(current.getLeverage()))
                || (dto.getMarginType() != null
                && normalizeMargin(dto.getMarginType()) != normalizeMargin(current.getMarginType()));
    }

    private static int normalizeLeverage(Integer leverage) {
        return leverage == null ? 1 : leverage;
    }

    private static com.vertex.model.entity.trading.MarginType normalizeMargin(com.vertex.model.entity.trading.MarginType marginType) {
        return marginType == null ? com.vertex.model.entity.trading.MarginType.ISOLATED : marginType;
    }

    /** TARGET 策略是否已有状态 / 调仓记录 / 订单（用于禁止在 PAPER-LIVE 之间切换） */
    private boolean hasTargetHistory(Long strategyId) {
        if (strategyId == null) return false;
        if (hasTargetRecords(strategyId)) return true;
        Long orders = orderRefMapper.selectCount(new LambdaQueryWrapper<com.vertex.model.entity.trading.Order>()
                .eq(com.vertex.model.entity.trading.Order::getStrategyId, strategyId));
        return orders != null && orders > 0;
    }

    private boolean hasTargetRecords(Long strategyId) {
        if (targetStateRefMapper.selectById(strategyId) != null) return true;
        Long rebalances = targetRebalanceRefMapper.selectCount(new LambdaQueryWrapper<TargetRebalance>()
                .eq(TargetRebalance::getStrategyId, strategyId));
        return rebalances != null && rebalances > 0;
    }

    /** 策略是否还有未确认（SUBMITTED）订单 */
    private boolean hasUnconfirmedOrder(Long strategyId) {
        if (strategyId == null) return false;
        Long orders = orderRefMapper.selectCount(new LambdaQueryWrapper<com.vertex.model.entity.trading.Order>()
                .eq(com.vertex.model.entity.trading.Order::getStrategyId, strategyId)
                .eq(com.vertex.model.entity.trading.Order::getStatus, com.vertex.model.entity.trading.OrderStatus.SUBMITTED)
                .eq(com.vertex.model.entity.trading.Order::getDeleted, 0));
        return orders != null && orders > 0;
    }

    /** 数值型开关必须为空或 0 */
    private static void requireOff(String name, BigDecimal... values) {
        for (BigDecimal value : values) {
            if (value != null && value.signum() != 0) {
                throw targetParam("TARGET 策略不能配置" + name + "，请留空或填 0");
            }
        }
    }

    private static BizException targetParam(String message) {
        return new BizException(GlobalError.PARAM_ERROR.getCode(), message);
    }
}
