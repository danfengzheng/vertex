package com.vertex.model.entity.system;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 交易设置修改记录；密钥项只记末 4 位。old/new 为 null 表示默认值 */
@Data
@TableName("sys_config_history")
public class SysConfigHistory {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String configKey;

    /** 该键的第几次修改，与 config_key 一起唯一，防止并发互相覆盖 */
    private Integer version;

    private String oldValue;

    private String newValue;

    private Long updateBy;

    private LocalDateTime updateTime;
}
