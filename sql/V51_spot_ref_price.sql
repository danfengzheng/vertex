-- ============================================================================
-- V51: 止损止盈按现货基准价计算
--
-- 【执行顺序】必须在 V50 之后、先于新版后端执行（Order / Position 实体会带上新列）。
-- 【兼容】只新增可空列，不回填；旧版后端可继续运行，回退代码时无需回退本脚本。
--   已有持仓的新列为 NULL，止损止盈价不变，之后的计算仍按开仓均价。
-- 【可重复执行】列已存在时跳过。
-- ============================================================================

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'trd_order' AND COLUMN_NAME = 'spot_ref_price') = 0,
    'ALTER TABLE trd_order ADD COLUMN spot_ref_price DECIMAL(30,10) DEFAULT NULL COMMENT ''合约实盘开仓/加仓单提交时的现货价（止损止盈基准）''',
    'SELECT ''trd_order.spot_ref_price 已存在''');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'trd_position' AND COLUMN_NAME = 'spot_ref_price') = 0,
    'ALTER TABLE trd_position ADD COLUMN spot_ref_price DECIMAL(30,10) DEFAULT NULL COMMENT ''现货基准价，只用于计算止损止盈；NULL 时按开仓均价''',
    'SELECT ''trd_position.spot_ref_price 已存在''');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
