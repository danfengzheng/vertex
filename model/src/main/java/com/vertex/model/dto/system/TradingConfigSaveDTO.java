package com.vertex.model.dto.system;

import lombok.Data;
import lombok.ToString;

import java.util.List;

/** 交易设置批量保存 */
@Data
public class TradingConfigSaveDTO {

    private List<Item> items;

    /** 打开实盘开关或关闭实时止损时必须为 true */
    private boolean confirm;

    @Data
    public static class Item {
        private String key;
        /** 新值；token 留空表示不改 */
        @ToString.Exclude
        private String value;
        /** true = 恢复默认（删除该行） */
        private boolean reset;
        /** 页面读到的版本号 */
        private Integer version;
    }
}
