-- V54: 修正模拟盘未平仓合约持仓上显示错误的杠杆和保证金模式（可选，只影响界面显示）
--
-- 原因：第 3B 期之后，信号类策略的模拟盘开仓没有把策略的杠杆、保证金模式写进持仓，
--       落成了数据库默认的 1 倍、逐仓。仓位数量、盈亏、止损止盈不受影响。
-- 在新后端部署之后执行。可重复执行。不改实盘持仓，不改已平仓记录。
-- 两张表的字符排序规则可能不同，所以比较时用 BINARY。
-- 按策略当前的配置回填；如果开仓后改过策略杠杆，显示的是改后的值。

UPDATE trd_position p
JOIN stg_strategy s ON s.id = p.strategy_id
SET p.leverage = s.leverage,
    p.margin_type = COALESCE(s.margin_type, 'ISOLATED')
WHERE p.status = 'OPEN'
  AND p.deleted = 0
  AND p.trade_mode = 'PAPER'
  AND p.market_type <> 'SPOT'
  AND s.strategy_type = 'SIGNAL'
  AND (p.leverage <> s.leverage OR p.leverage IS NULL
       OR BINARY p.margin_type <> BINARY COALESCE(s.margin_type, 'ISOLATED') OR p.margin_type IS NULL);

-- 核对：杠杆和保证金模式应与策略一致
SELECT s.name, p.symbol, p.side, p.quantity, p.leverage, p.margin_type
FROM trd_position p JOIN stg_strategy s ON s.id = p.strategy_id
WHERE p.status = 'OPEN' AND p.deleted = 0 AND p.trade_mode = 'PAPER' AND p.market_type <> 'SPOT';
