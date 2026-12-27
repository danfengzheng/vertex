package com.vertex.service.order.service.impl;

import com.vertex.service.order.client.BinanceFuturesClient;
import com.vertex.service.order.mapper.PositionMapper;
import com.vertex.service.order.notify.CompositeTradeNotifier;

public final class NoSleepFuturesCloseService {
    public static FuturesCloseService create(BinanceFuturesClient client, PositionMapper positions,
                                             CompositeTradeNotifier notifier) {
        return new FuturesCloseService(client, positions, notifier) {
            @Override
            void sleep(long millis) {
            }
        };
    }
}
