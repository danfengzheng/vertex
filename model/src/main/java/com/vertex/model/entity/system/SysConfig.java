package com.vertex.model.entity.system;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.LocalDateTime;

/** 交易设置：每个键一行；没有行表示用 yaml */
@Data
@TableName("sys_config")
public class SysConfig {

    @TableId(type = IdType.INPUT)
    private String configKey;

    /** 密钥项存密文 */
    @ToString.Exclude
    private String configValue;

    private Integer version;

    private Long updateBy;

    private LocalDateTime updateTime;
}
