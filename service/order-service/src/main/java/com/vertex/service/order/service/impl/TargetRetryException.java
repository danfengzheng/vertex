package com.vertex.service.order.service.impl;

/**
 * TARGET 调仓本次无法完成、需要下次重试的情况（取不到价格、数量过小、模拟成交失败）。
 * <p>
 * 抛出后事务回滚：已执行档数和 last_bar_time 都不变，策略服务下次会重新提交同一根 K 线。
 * 不属于程序错误，日志按告警（去重）处理，与数据库异常区分开。
 * </p>
 */
class TargetRetryException extends RuntimeException {

    TargetRetryException(String message) {
        super(message);
    }
}
