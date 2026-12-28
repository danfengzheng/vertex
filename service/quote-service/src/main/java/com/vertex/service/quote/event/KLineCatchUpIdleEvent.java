package com.vertex.service.quote.event;

import com.vertex.model.entity.quote.KLineInterval;

/**
 * 某个周期的补数全部结束（没有进行中、排队中或失败待重试的任务），本地数据可以用了。
 * 补数期间被跳过的策略评估据此补做。
 */
public record KLineCatchUpIdleEvent(String exchange, String symbol, KLineInterval interval) {
}
