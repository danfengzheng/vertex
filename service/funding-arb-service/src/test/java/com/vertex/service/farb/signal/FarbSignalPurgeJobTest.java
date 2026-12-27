package com.vertex.service.farb.signal;

import com.vertex.service.farb.config.FarbProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证清理任务：五个前缀互相隔离（一个抛异常不影响其余），TTL=0 直接返回不访问存储。
 */
class FarbSignalPurgeJobTest {

    FarbProperties properties;
    FarbSignalStore signalStore;
    FarbSignalPurgeJob job;

    @BeforeEach
    void setUp() {
        properties = Mockito.mock(FarbProperties.class);
        signalStore = Mockito.mock(FarbSignalStore.class);
        job = new FarbSignalPurgeJob(properties, signalStore);
    }

    @Test
    void firstPrefixThrows_othersStillRun() {
        when(properties.getSignalTtlDays()).thenReturn(180);
        when(signalStore.purgeExpired(eq(FarbSignalStore.PFX_PREM), anyLong()))
                .thenThrow(new RuntimeException("boom"));
        when(signalStore.purgeExpired(eq(FarbSignalStore.PFX_OI), anyLong())).thenReturn(1);
        when(signalStore.purgeExpired(eq(FarbSignalStore.PFX_LSR), anyLong())).thenReturn(2);
        when(signalStore.purgeExpired(eq(FarbSignalStore.PFX_TBSR), anyLong())).thenReturn(3);
        when(signalStore.purgeExpired(eq(FarbSignalStore.PFX_VOL), anyLong())).thenReturn(4);

        job.purge();

        // 第一个前缀失败，其余四个仍执行
        verify(signalStore, times(1)).purgeExpired(eq(FarbSignalStore.PFX_PREM), anyLong());
        verify(signalStore, times(1)).purgeExpired(eq(FarbSignalStore.PFX_OI), anyLong());
        verify(signalStore, times(1)).purgeExpired(eq(FarbSignalStore.PFX_LSR), anyLong());
        verify(signalStore, times(1)).purgeExpired(eq(FarbSignalStore.PFX_TBSR), anyLong());
        verify(signalStore, times(1)).purgeExpired(eq(FarbSignalStore.PFX_VOL), anyLong());
    }

    @Test
    void ttlZero_doesNotTouchStorage() {
        when(properties.getSignalTtlDays()).thenReturn(0);

        job.purge();

        verify(signalStore, never()).purgeExpired(anyString(), anyLong());
    }
}
