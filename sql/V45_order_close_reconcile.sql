-- ============================================================================
-- V45: 合约平仓按订单号对账（修复成功的平仓单被误判失败而重复下单）
-- 必须在发布新版后端之前执行；只新增列，旧版后端可继续运行，回退代码时无需回退本脚本
-- ============================================================================

ALTER TABLE trd_order
    ADD COLUMN client_order_id   VARCHAR(36) DEFAULT NULL
        COMMENT '自定义订单号（newClientOrderId），下单结果不明时凭此向交易所查单',
    ADD COLUMN reduce_only       TINYINT(1)  NOT NULL DEFAULT 0
        COMMENT '是否平仓/减仓单',
    ADD COLUMN take_profit_stage INT         DEFAULT NULL
        COMMENT '分阶段止盈减仓单对应的目标阶段';
