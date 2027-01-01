package com.vertex.model.vo.system;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/** 交易设置页面数据。密钥项不返回值，只返回是否已设置和末 4 位 */
@Data
public class TradingConfigVO {

    /** false = 还没执行 V58 */
    private boolean tableReady;

    /** 当前慢腿实盘持仓数；null = 无法确认 */
    private Integer targetLivePositions;

    private List<Item> items;

    private List<History> history;

    @Data
    public static class Item {
        private String key;
        /** BOOLEAN / DECIMAL / INTEGER / SECRET / TEXT */
        private String type;
        /** 当前值；null = 使用各发送方 yaml 或未知 */
        private String value;
        /** yaml 默认值；密钥和 chat id 不返回 */
        private String defaultValue;
        /** 是否为表里保存的值 */
        private boolean modified;
        private String min;
        private String max;
        private int version;
        /** 密钥项：末 4 位；无法解密时为 null */
        private String secretTail;
        /** 表里的值无法使用（损坏或无法解密），运行时已回退 */
        private boolean broken;
    }

    @Data
    public static class History {
        private String key;
        private String oldValue;
        private String newValue;
        private String updateBy;
        private LocalDateTime updateTime;
    }
}
