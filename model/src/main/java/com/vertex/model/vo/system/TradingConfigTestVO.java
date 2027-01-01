package com.vertex.model.vo.system;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 发送测试消息的结果 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class TradingConfigTestVO {

    private boolean success;

    private String message;
}
