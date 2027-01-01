-- ============================================
-- V58_trading_config.sql
-- 交易设置：常用交易开关和 Telegram 配置存库，改完几秒内生效。
-- 本脚本不插入任何配置值，表为空时一切按 yaml 执行。
-- 幂等：可重复执行。
-- ============================================

CREATE TABLE IF NOT EXISTS `sys_config` (
    `config_key`   VARCHAR(64)   NOT NULL PRIMARY KEY COMMENT '代码白名单里的键',
    `config_value` VARCHAR(1024) NOT NULL COMMENT '密钥项为 AES-GCM 密文',
    `version`      INT           NOT NULL COMMENT '该键的修改次数',
    `update_by`    BIGINT        DEFAULT NULL,
    `update_time`  DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='交易设置';

CREATE TABLE IF NOT EXISTS `sys_config_history` (
    `id`          BIGINT        NOT NULL PRIMARY KEY,
    `config_key`  VARCHAR(64)   NOT NULL,
    `version`     INT           NOT NULL,
    `old_value`   VARCHAR(256)  DEFAULT NULL COMMENT 'NULL=默认；密钥只记末4位',
    `new_value`   VARCHAR(256)  DEFAULT NULL COMMENT 'NULL=恢复默认；密钥只记末4位',
    `update_by`   BIGINT        DEFAULT NULL,
    `update_time` DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY `uk_config_history_version` (`config_key`, `version`),
    KEY `idx_config_history_time` (`update_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='交易设置修改记录';

-- 菜单：系统管理（id=1）下「交易设置」（id=14）
INSERT INTO `sys_menu`
    (id, parent_id, name, i18n_key, path, component, icon, `type`, permission, sort, status, deleted, create_time, update_time)
VALUES
    (14, 1, '交易设置', 'text.system.tradingConfig', '/trading-config',
     'TradingConfig', 'ControlOutlined', 1, 'system:trading-config', 4, 1, 0, NOW(), NOW())
ON DUPLICATE KEY UPDATE
    parent_id   = VALUES(parent_id),
    name        = VALUES(name),
    i18n_key    = VALUES(i18n_key),
    path        = VALUES(path),
    component   = VALUES(component),
    icon        = VALUES(icon),
    `type`      = VALUES(`type`),
    permission  = VALUES(permission),
    sort        = VALUES(sort),
    status      = VALUES(status),
    deleted     = 0,
    update_time = NOW();

-- 只授给管理员角色
INSERT IGNORE INTO `sys_role_menu`
    (id, role_id, menu_id, create_by, create_time, update_by, update_time, deleted)
SELECT
    9000000000 + ROW_NUMBER() OVER (ORDER BY r.id) + 400 AS id,
    r.id AS role_id,
    14   AS menu_id,
    1, NOW(), 1, NOW(), 0
FROM `sys_role` r
WHERE r.code = 'administrator' AND r.deleted = 0;

-- 软删除恢复
UPDATE `sys_menu` SET deleted = 0, update_time = NOW() WHERE id = 14 AND deleted = 1;
UPDATE `sys_role_menu` SET deleted = 0, update_time = NOW() WHERE menu_id = 14 AND deleted = 1;
