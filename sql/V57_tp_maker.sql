-- ============================================================================
-- V57: 合约实盘“止盈改挂单”
--
-- 只建两张新表，不改任何现有表；可重复执行。
-- 不执行本脚本时功能整体视为关闭，其他功能不受影响。
-- 全局闸门 vertex.trading.tp-maker-live-enabled 默认关闭。
-- ============================================================================

CREATE TABLE IF NOT EXISTS stg_strategy_tp (
    strategy_id     BIGINT        NOT NULL COMMENT '策略ID',
    enabled         TINYINT       NOT NULL DEFAULT 0 COMMENT '是否把止盈改成挂单',
    maker_fee_rate  DECIMAL(10,6) NOT NULL DEFAULT 0.000200 COMMENT '挂单费率，仅在取不到成交明细时用于估算',
    enabled_at_ms   BIGINT        DEFAULT NULL COMMENT '开关打开的时间（毫秒），此后新开的持仓才挂单',
    update_time     DATETIME      DEFAULT NULL,
    PRIMARY KEY (strategy_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '策略的止盈挂单开关';

CREATE TABLE IF NOT EXISTS trd_tp_order (
    id                BIGINT         NOT NULL,
    position_id       BIGINT         NOT NULL,
    strategy_id       BIGINT         NOT NULL,
    account_id        BIGINT         NOT NULL,
    symbol            VARCHAR(40)    NOT NULL,
    side              VARCHAR(8)     NOT NULL COMMENT '订单方向 BUY/SELL',
    client_order_id   VARCHAR(40)    NOT NULL,
    exchange_order_id VARCHAR(64)    DEFAULT NULL,
    price             DECIMAL(30,10) NOT NULL,
    quantity          DECIMAL(30,10) NOT NULL,
    step_size         DECIMAL(30,10) NOT NULL COMMENT '挂单时的数量步长',
    booked_qty        DECIMAL(30,10) NOT NULL DEFAULT 0 COMMENT '已入账的累计成交量',
    booked_quote      DECIMAL(36,12) NOT NULL DEFAULT 0 COMMENT '已入账的累计成交额',
    booked_fee        DECIMAL(30,10) NOT NULL DEFAULT 0 COMMENT '已记账的累计手续费',
    fee_pending       TINYINT        NOT NULL DEFAULT 0,
    fee_order_id      BIGINT         DEFAULT NULL COMMENT '最近一条增量订单，手续费记到它上面',
    state             VARCHAR(16)    NOT NULL COMMENT 'PLACING/RESTING/CANCELING/UNKNOWN/DONE/REJECTED',
    exchange_status   VARCHAR(20)    DEFAULT NULL,
    message           VARCHAR(255)   DEFAULT NULL,
    active_flag       TINYINT        DEFAULT NULL COMMENT '活动行=1，结束=NULL',
    create_time       DATETIME       NOT NULL,
    update_time       DATETIME       NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_tp_client_order (client_order_id),
    UNIQUE KEY uk_tp_position_active (position_id, active_flag),
    KEY idx_tp_active (active_flag),
    KEY idx_tp_fee_pending (fee_pending),
    KEY idx_tp_account_symbol (account_id, symbol)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '止盈挂单';
