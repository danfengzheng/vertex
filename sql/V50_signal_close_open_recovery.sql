-- ============================================================================
-- V50: V015-2 第 3B 期 —— 合约实盘订单“先入账、后查手续费”、限价开仓单增量入账
--
-- 【执行顺序】必须在 V49 之后、先于新版后端执行（只加列，旧版后端可继续运行）。
-- ============================================================================

ALTER TABLE trd_order
    ADD COLUMN fee_pending     TINYINT(1) NOT NULL DEFAULT 0
        COMMENT '1=已入账、真实手续费尚未记',
    ADD COLUMN fee_position_id BIGINT     DEFAULT NULL
        COMMENT '手续费应记到的持仓ID',
    ADD COLUMN booked_quantity DECIMAL(30,10) NOT NULL DEFAULT 0
        COMMENT '限价开仓单已入账的累计成交量',
    ADD COLUMN booked_quote    DECIMAL(30,10) NOT NULL DEFAULT 0
        COMMENT '限价开仓单已入账的累计成交额',
    ADD COLUMN open_position_id BIGINT    DEFAULT NULL
        COMMENT '限价开仓单成交进入的持仓ID',
    ADD COLUMN close_extra     TINYINT(1) NOT NULL DEFAULT 0
        COMMENT '1=持仓平掉后又成交的部分待全平';
