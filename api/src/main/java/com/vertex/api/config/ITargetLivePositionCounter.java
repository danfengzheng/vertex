package com.vertex.api.config;

/**
 * 当前未平仓的慢腿（TARGET）实盘持仓数。取不到时抛异常，不要返回 0。
 */
public interface ITargetLivePositionCounter {

    int countOpen();
}
