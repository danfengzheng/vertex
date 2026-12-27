-- ============================================================================
-- V49: V015-2 第 3 期 —— 慢腿合约实盘下单 + 总权益仓位 + 双向持仓修复
--
-- 【执行顺序】必须先于新版后端执行（本脚本只加列，旧版后端可继续运行）。
--   - trd_order.partial_close：Order 实体会带上这一列，不执行会导致订单读写失败。
--   - stg_strategy.capital_base：Strategy 实体会带上这一列。
--   - stg_target_state 的 pending_* 列：TargetState 实体会带上这些列。
--
-- 【兼容】只新增列，全部带默认值（或可空）。旧版后端不认识新列，仍可继续读写。
--   回退代码时无需回退本脚本。
-- ============================================================================

-- 1. 减仓单标记：partial_close=1 表示这是减仓单（不是全平）。
--    FuturesCloseService 全平判定需要它（见第 3 期改动）。
ALTER TABLE trd_order
    ADD COLUMN partial_close TINYINT(1) NOT NULL DEFAULT 0
        COMMENT '是否减仓单（1=减仓/非全平，0=开仓或全平）';

-- 2. 资金基数：AVAILABLE=按可用余额（默认，与现在一致）；EQUITY=按总权益（marginBalance）。
--    仅 LIVE + PERCENT 生效。
ALTER TABLE stg_strategy
    ADD COLUMN capital_base VARCHAR(10) NOT NULL DEFAULT 'AVAILABLE'
        COMMENT '资金基数：AVAILABLE 可用余额 / EQUITY 总权益（marginBalance）';

-- 3. stg_target_state 增加“未完成调仓”字段，记录已经下到交易所、结果尚未确认的调仓。
--    清空时（结果确认/回滚后）必须真的写成 NULL（MyBatis-Plus 默认会跳过 null 字段，
--    这里在实体上对这几列标记 updateStrategy=ALWAYS，见 TargetState 实体注释）。
ALTER TABLE stg_target_state
    ADD COLUMN pending_order_id     BIGINT         DEFAULT NULL COMMENT '未完成调仓对应的订单ID（trd_order.id）',
    ADD COLUMN pending_bar_time     BIGINT         DEFAULT NULL COMMENT '未完成调仓的 4h K 线开盘时间（毫秒）',
    ADD COLUMN pending_from_level   INT            DEFAULT NULL COMMENT '未完成调仓前已执行档数',
    ADD COLUMN pending_raw_level    INT            DEFAULT NULL COMMENT '未完成调仓该根 K 线的原始档数',
    ADD COLUMN pending_to_level     INT            DEFAULT NULL COMMENT '未完成调仓的目标档数',
    ADD COLUMN pending_equity       DECIMAL(30,10) DEFAULT NULL COMMENT '未完成调仓时的总权益',
    ADD COLUMN pending_pre_position_id BIGINT      DEFAULT NULL COMMENT '未完成加仓前的持仓ID（null=当时无持仓；用于判断加仓前的持仓是否已被止损平掉）',
    ADD COLUMN attempts             INT            NOT NULL DEFAULT 0 COMMENT '该根 K 线已被拒次数（用于拒单重试上限）',
    ADD COLUMN next_retry_time      DATETIME       DEFAULT NULL COMMENT '下次允许重试的时间（拒单退避）',
    ADD COLUMN pending_locked       TINYINT(1)     DEFAULT NULL COMMENT '未完成调仓解析出的锁定状态',
    ADD COLUMN retry_bar_time       BIGINT         DEFAULT NULL COMMENT '拒单重试对应的 K 线',
    ADD COLUMN retry_level          INT            DEFAULT NULL COMMENT '拒单重试对应的目标档数',
    ADD COLUMN close_extra          TINYINT(1)     NOT NULL DEFAULT 0 COMMENT '1=加仓成交时原持仓已被平掉，多出的仓位待全平';
