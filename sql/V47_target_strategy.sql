-- ============================================================================
-- V47: 慢腿目标档位策略（TARGET）：策略类型 + 档位状态 + 调仓记录
--
-- 【执行顺序】必须在启动新版后端之前执行。
--   Strategy 实体新增了 strategy_type 字段，MyBatis-Plus 查询会带上这一列，
--   不执行本脚本会导致所有策略查询失败（Unknown column 'strategy_type'）。
-- 【兼容】只新增列和表：strategy_type 带默认值 SIGNAL，旧版后端不认识新列，
--   仍可继续读写 stg_strategy；回退代码时无需回退本脚本。
--
-- 止损比例直接用 stg_strategy.stop_loss_pct（8 表示 8%，空或 0 关闭）；
-- 档位周期固定为 30/60/120/240，不做配置。
-- ============================================================================

ALTER TABLE stg_strategy
    ADD COLUMN strategy_type VARCHAR(10) NOT NULL DEFAULT 'SIGNAL'
        COMMENT '策略类型：SIGNAL 指标信号策略 / TARGET 4h 通道档位策略（慢腿，仅模拟盘）';

-- 每个策略一行：已执行档位、止损锁定、最近已处理的 4h K 线
CREATE TABLE IF NOT EXISTS stg_target_state (
    strategy_id    BIGINT       NOT NULL COMMENT '策略ID（stg_strategy.id）',
    executed_level INT          NOT NULL DEFAULT 0 COMMENT '已执行的目标档数 0~4',
    stop_locked    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否止损锁定：1=持仓被止损或人工平掉，等 4h 档数归零后解锁',
    last_bar_time  BIGINT       DEFAULT NULL COMMENT '已处理的最近一根 4h K 线开盘时间（毫秒）',
    create_time    DATETIME     DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（UTC）',
    update_time    DATETIME     DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间（UTC）',
    PRIMARY KEY (strategy_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT = '慢腿目标档位策略状态';

-- 每次调仓一行；(strategy_id, bar_time) 唯一，保证同一根 4h K 线最多调仓一次
CREATE TABLE IF NOT EXISTS stg_target_rebalance (
    id           BIGINT         NOT NULL COMMENT '主键',
    strategy_id  BIGINT         NOT NULL COMMENT '策略ID',
    bar_time     BIGINT         NOT NULL COMMENT '触发本次调仓的 4h K 线开盘时间（毫秒）',
    reason       VARCHAR(20)    NOT NULL COMMENT '原因：REBALANCE 档位变化调仓',
    from_level   INT            NOT NULL COMMENT '调仓前已执行档数',
    target_level INT            NOT NULL COMMENT '该根 K 线计算出的档数（0~4）',
    to_level     INT            NOT NULL COMMENT '调仓后已执行档数',
    quantity     DECIMAL(30, 10) NOT NULL DEFAULT 0 COMMENT '成交数量，正数加仓、负数减仓',
    price        DECIMAL(30, 10)  DEFAULT NULL COMMENT '成交价',
    equity       DECIMAL(30, 10)  DEFAULT NULL COMMENT '调仓时的总权益',
    order_id     BIGINT         DEFAULT NULL COMMENT '对应的订单ID（trd_order.id）',
    status       VARCHAR(20)    NOT NULL COMMENT '状态：SUCCESS',
    message      VARCHAR(500)   DEFAULT NULL COMMENT '备注',
    create_time  DATETIME       DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_strategy_bar (strategy_id, bar_time)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT = '慢腿目标档位调仓记录';
