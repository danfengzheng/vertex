-- ============================================================================
-- V48: V015-2 快慢两条模拟盘策略（ETH-SWAP-V015-2-FAST / ETH-SWAP-V015-2-SLOW）
--
-- 【执行顺序（代码已确认）】
--   1. 先执行 V47_target_strategy.sql（stg_strategy 新增 strategy_type 列；新版后端的
--      Strategy 实体查询会带上这一列，不先执行会导致所有策略查询失败）
--   2. 启动新版后端
--   3. 再执行本脚本
--   4. 最后重启后端，或在页面把两条策略各停用再启用
--   为什么需要第 4 步：直接 INSERT 不会触发后端做行情订阅和 K 线预热。订阅与预热只在
--   两处执行：页面启用策略时（StrategyServiceImpl.enable → autoSubscribe + warmup），
--   或后端启动完成时（StrategyStartupRecovery 在 ApplicationReadyEvent 订阅、预热并补跑
--   TARGET 策略）。不重启也不停用再启用，两条策略虽然 enabled=1，但收不到行情、K 线
--   数据不够，不会按预期交易。慢腿还需要至少 1000 根已收盘 4h K 线才能计算档位，
--   预热会自动通过 REST 回填；数据不足/缺口时只告警、不调仓。
--
-- 【两条策略】
--   快腿 ETH-SWAP-V015-2-FAST（id 2100000000000000151）：SIGNAL，M5，PAPER
--     入场指标与 V46 相同（1h 量比 2.4、5m 量比 1.5）；没有出场指标（不要 V46 的反向平仓）。
--     止损 4%、止盈 2%、止损后停 24 小时。
--   慢腿 ETH-SWAP-V015-2-SLOW（id 2100000000000000152）：TARGET，H4，PAPER
--     4h 通道 30/60/120/240，indicator_configs='[]'，止损 8%、无止盈、不止损后停。
--     其他全部参数能通过后端 TARGET 校验（止盈/ATR/移动止损/出场指标/最大持仓根数等均为空或 0）。
--   两条都是 AUTO、PERCENT、仓位比例 0.26、杠杆 2、手续费率 0.0005、初始资金 10000、
--   enabled=1、auto_trade=1；账户和创建人沿用 id=1（ETH-SWAP-3）的账户与创建人。
--
-- 【资金账本】
--   两条策略在模拟盘里各自有独立的资金账本（各自 initial_capital=10000，各自记录已实现/
--   未实现盈亏，互不共享）。合并回测里两腿共用同一份初始资金和总权益。所以两条模拟盘
--   策略合起来的成绩只能与合并回测近似比较，不会逐笔相同；两腿的盈亏不能简单与合并回测
--   的“初始资金 10000”直接对照。
--
-- 【其它】
--   - 不修改任何已有策略（只新增两条，id 不存在时才插入）；可重复执行。
--   - 模拟盘不会向交易所下单。
--   - 账户必须是 U 本位合约账户（否则快腿不会开空；慢腿只有做多，但 TARGET 校验要求
--     合约账户）。执行前检查应返回一行，market_type 应为 USDM/COINM（合约账户）。
--   - 本脚本没有在真实 MySQL 上执行过；指标 JSON 解析和慢腿字段的后端校验由单元测试核对。
-- ============================================================================

SET @now = NOW();
SET @fast_id = 2100000000000000151;
SET @slow_id = 2100000000000000152;

-- 执行前检查：应返回一行，market_type 应为合约账户（USDM / COINM）
SELECT s.id, s.name, s.account_id, a.market_type
FROM stg_strategy s LEFT JOIN trd_exchange_account a ON a.id = s.account_id
WHERE s.id = 1;

-- ─── 快腿：ETH-SWAP-V015-2-FAST ─────────────────────────────────────────────
INSERT INTO stg_strategy (
    id, name, description,
    exchange, symbol, `interval`, strategy_type,
    indicator_configs, exit_indicator_configs,
    enabled, auto_trade, min_signal_strength,
    trade_mode, execution_mode, account_id,
    position_sizing, position_ratio,
    initial_capital, stop_loss_pct, take_profit_pct, fee_rate,
    leverage, margin_type, pause_on_stop_loss,
    move_stop_to_breakeven_after_stage, ema_trailing_enabled,
    create_by, create_time, update_by, update_time, deleted
)
SELECT
    @fast_id,
    'ETH-SWAP-V015-2-FAST',
    'V015-2 快腿：1h 量比 2.4 + 5m 量比 1.5，无出场指标，4% 止损 / 2% 止盈，模拟盘',
    'binance', 'ETHUSDT', 'M5', 'SIGNAL',
    '[{"indicatorType":"RSI","interval":"M15","hardFilter":true,"params":{"period":14},"filterConditions":[{"applyTo":"BUY","field":"rsi14","op":"LT","threshold":75.0}]},{"indicatorType":"SUPERTREND","interval":"H1","hardFilter":true,"params":{"period":10,"multiplier":2},"filterConditions":[{"applyTo":"BUY","field":"trend","op":"GT","threshold":0.0},{"applyTo":"SELL","field":"trend","op":"LT","threshold":0.0}]},{"indicatorType":"VOL_CONFIRM","interval":"H1","weight":30,"penaltyWeight":0,"params":{"period":20,"volMultiplier":2.4},"buyConditions":[],"sellConditions":[]},{"indicatorType":"VOL_CONFIRM","interval":"M5","weight":40,"penaltyWeight":0,"params":{"period":20,"volMultiplier":1.5},"buyConditions":[],"sellConditions":[]},{"indicatorType":"ATR","interval":"M15","weight":30,"penaltyWeight":0,"params":{"period":20},"buyConditions":[],"sellConditions":[]},{"indicatorType":"ADX","interval":"M30","hardFilter":true,"params":{"period":14,"trendThreshold":25},"filterConditions":[]}]',
    '[]',               -- 无出场指标（不使用 V46 的放量反向平仓）
    1,                  -- enabled
    1,                  -- auto_trade
    60,
    'AUTO', 'PAPER',
    live.account_id,
    'PERCENT',
    0.26,               -- 仓位比例（与慢腿相同的满仓敞口）
    10000,
    4.00,               -- 止损 4%
    2.00,               -- 止盈 2%
    0.0005,             -- 万 5
    2, 'CROSS',
    1,                  -- 止损后停 24 小时
    0, 0,               -- 不保本移动止损、不启用 EMA 移动止损
    live.create_by, @now, live.create_by, @now, 0
FROM stg_strategy live
WHERE live.id = 1
  AND NOT EXISTS (SELECT 1 FROM (SELECT id FROM stg_strategy) x WHERE x.id = @fast_id);

-- ─── 慢腿：ETH-SWAP-V015-2-SLOW ─────────────────────────────────────────────
INSERT INTO stg_strategy (
    id, name, description,
    exchange, symbol, `interval`, strategy_type,
    indicator_configs, exit_indicator_configs,
    enabled, auto_trade, min_signal_strength,
    trade_mode, execution_mode, account_id,
    position_sizing, position_ratio,
    initial_capital, stop_loss_pct, take_profit_pct, fee_rate,
    leverage, margin_type,
    max_holding_bars,
    atr_stop_multiplier, atr_take_profit_multiplier,
    initial_stop_multiplier, breakeven_activation_multiplier,
    trailing_activation_multiplier, trailing_distance_multiplier,
    atr_interval, trailing_drop_pct, super_trend_sl_offset_pct,
    exit_on_opposite_vote_ratio, pause_on_stop_loss,
    take_profit_pct1, take_profit_size1,
    take_profit_pct2, take_profit_size2,
    take_profit_pct3, take_profit_size3,
    move_stop_to_breakeven_after_stage,
    ema_trail_period, ema_trail_lookback, ema_trail_buffer_pct, ema_trailing_enabled,
    create_by, create_time, update_by, update_time, deleted
)
SELECT
    @slow_id,
    'ETH-SWAP-V015-2-SLOW',
    'V015-2 慢腿：4h 通道 30/60/120/240 档位，8% 止损，模拟盘',
    'binance', 'ETHUSDT', 'H4', 'TARGET',
    '[]',               -- TARGET 策略不使用指标，固定空数组
    '[]',               -- 无出场指标
    1,                  -- enabled
    1,                  -- auto_trade
    60,                 -- TARGET 不使用最低信号强度
    'AUTO', 'PAPER',
    live.account_id,
    'PERCENT',
    0.26,               -- 仓位比例（2 倍杠杆下满仓敞口约 0.52 倍权益）
    10000,
    8.00,               -- 止损 8%（空或 0 关闭）
    NULL,               -- 无止盈
    0.0005,             -- 万 5
    2, 'CROSS',
    NULL,               -- 不限制持仓 K 线根数
    NULL, NULL,         -- 无 ATR 止损/止盈
    NULL, NULL, NULL, NULL,   -- 无移动 ATR 止损
    NULL, NULL, NULL,   -- 无 ATR 专用周期、无峰值回撤、无 SuperTrend 止损
    NULL, 0,            -- 无反向投票出场，不止损后停 24 小时
    NULL, NULL, NULL, NULL, NULL, NULL,   -- 无分阶段止盈
    0,                  -- 不启用保本上移
    NULL, NULL, NULL, 0,  -- 不启用 EMA 移动止损（ema_trailing_enabled 必须显式 0，列默认是 1）
    live.create_by, @now, live.create_by, @now, 0
FROM stg_strategy live
WHERE live.id = 1
  AND NOT EXISTS (SELECT 1 FROM (SELECT id FROM stg_strategy) x WHERE x.id = @slow_id);

-- 执行后检查：应返回两行（两个 JSON_VALID 都为 1）
--   fast: strategy_type=SIGNAL, interval=M5, execution_mode=PAPER, enabled=1, auto_trade=1,
--         entry_ok=1, exit_ok=1（'[]'），stop_loss_pct=4.00, take_profit_pct=2.00, pause_on_stop_loss=1
--   slow: strategy_type=TARGET, interval=H4, execution_mode=PAPER, enabled=1, auto_trade=1,
--         entry_ok=1（'[]'）, exit_ok=1（'[]'），stop_loss_pct=8.00, take_profit_pct 为空，
--         pause_on_stop_loss=0, ema_trailing_enabled=0
SELECT id, name, strategy_type, `interval`, execution_mode, enabled, auto_trade,
       position_sizing, position_ratio, initial_capital, leverage,
       stop_loss_pct, take_profit_pct, fee_rate, pause_on_stop_loss,
       ema_trailing_enabled,
       JSON_VALID(indicator_configs) AS entry_ok,
       JSON_VALID(exit_indicator_configs) AS exit_ok
FROM stg_strategy
WHERE id IN (@fast_id, @slow_id)
ORDER BY id;

-- 停用（保留记录，不会删除已产生的持仓/订单/调仓记录）：
-- UPDATE stg_strategy SET enabled = 0 WHERE id IN (2100000000000000151, 2100000000000000152);
