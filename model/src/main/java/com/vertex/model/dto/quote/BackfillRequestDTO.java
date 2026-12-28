package com.vertex.model.dto.quote;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.util.List;

/**
 * 历史 K 线补全请求
 * <p>
 * 周期用枚举名（如 M5、H1）传字符串，由接口校验，以便返回明确的参数错误。
 * {@code intervals} 非空时以它为准，否则看 {@code interval}，都不传表示全部周期。
 */
@Data
public class BackfillRequestDTO {

    /** 交易对，如 BTC-USDT */
    @NotBlank(message = "交易对不能为空")
    private String symbol;

    /** 交易所，如 binance */
    @NotBlank(message = "交易所不能为空")
    private String exchange;

    /** 单个周期（兼容旧请求） */
    private String interval;

    /** 多个周期 */
    private List<String> intervals;

    /** 起始时间（毫秒时间戳） */
    private Long startTime;

    /** 结束时间（毫秒时间戳） */
    private Long endTime;

    /** 不传时间范围时拉取的最近条数，默认500 */
    @Max(value = 1000, message = "单次查询最多1000条")
    private Integer limit = 500;
}
