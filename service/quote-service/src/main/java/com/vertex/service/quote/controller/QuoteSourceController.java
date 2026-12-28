package com.vertex.service.quote.controller;

import com.vertex.api.quote.IKLineService;
import com.vertex.common.core.GlobalError;
import com.vertex.common.core.exception.BizException;
import com.vertex.model.dto.quote.BackfillRequestDTO;
import com.vertex.model.dto.quote.SubscribeRequestDTO;
import com.vertex.model.entity.quote.KLine;
import com.vertex.model.entity.quote.KLineInterval;
import com.vertex.model.vo.quote.DataSourceStatusVO;
import com.vertex.service.quote.service.QuoteBackfillService;
import com.vertex.service.quote.source.QuoteDataSource;
import com.vertex.service.quote.source.rest.KLineRestClient;
import com.vertex.web.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import com.vertex.common.core.annotation.RequiresPermission;

/**
 * 行情数据源管理控制器
 * <p>
 * 提供 WebSocket 数据源的生命周期管理、K线订阅/取消订阅，
 * 以及通过 REST API 进行历史数据补全（异步执行）。
 */
@Slf4j
@Tag(name = "行情数据源管理")
@Validated
@RestController
@RequestMapping("/admin/quote/source")
@RequiredArgsConstructor
public class QuoteSourceController {

    private final List<QuoteDataSource> dataSources;
    private final List<KLineRestClient> restClients;
    private final IKLineService klineService;
    private final QuoteBackfillService quoteBackfillService;

    /** 已结束任务的进度保留时间，过期后在下次提交或查询时清理 */
    static final long FINISHED_RETENTION_MS = 30 * 60_000L;

    /** 测试中替换 */
    LongSupplier clock = System::currentTimeMillis;

    /** 异步补全任务线程池 */
    private final ExecutorService backfillExecutor = Executors.newFixedThreadPool(2);

    /** 补全任务进度追踪 */
    private final Map<String, BackfillProgress> progressMap = new ConcurrentHashMap<>();

    @RequiresPermission("quote:source")
    @Operation(summary = "查看所有数据源状态")
    @GetMapping("/status")
    public Result<List<DataSourceStatusVO>> status() {
        List<DataSourceStatusVO> statusList = dataSources.stream()
                .map(ds -> DataSourceStatusVO.builder()
                        .exchange(ds.exchangeCode())
                        .connected(ds.isConnected())
                        .build())
                .toList();
        return Result.success(statusList);
    }

    @RequiresPermission("quote:source")
    @Operation(summary = "启动数据源")
    @PostMapping("/start")
    public Result<Void> start(@RequestParam @NotBlank(message = "交易所不能为空") String exchange) {
        QuoteDataSource ds = findDataSource(exchange);
        ds.start();
        return Result.success();
    }

    @RequiresPermission("quote:source")
    @Operation(summary = "停止数据源")
    @PostMapping("/stop")
    public Result<Void> stop(@RequestParam @NotBlank(message = "交易所不能为空") String exchange) {
        QuoteDataSource ds = findDataSource(exchange);
        ds.stop();
        return Result.success();
    }

    @RequiresPermission("quote:source")
    @Operation(summary = "查看指定交易所的活跃订阅列表")
    @GetMapping("/subscriptions")
    public Result<List<Map<String, String>>> subscriptions(
            @RequestParam @NotBlank(message = "交易所不能为空") String exchange) {
        QuoteDataSource ds = findDataSource(exchange);
        return Result.success(ds.getSubscriptions());
    }

    @RequiresPermission("quote:source")
    @Operation(summary = "订阅K线")
    @PostMapping("/subscribe")
    public Result<Void> subscribe(@RequestBody @Validated SubscribeRequestDTO dto) {
        QuoteDataSource ds = findDataSource(dto.getExchange());
        if (!ds.isConnected()) {
            throw new BizException(GlobalError.EXCHANGE_CONNECT_ERROR);
        }
        ds.subscribe(dto.getSymbol(), dto.getInterval());
        return Result.success();
    }

    @RequiresPermission("quote:source")
    @Operation(summary = "取消订阅K线")
    @PostMapping("/unsubscribe")
    public Result<Void> unsubscribe(@RequestBody @Validated SubscribeRequestDTO dto) {
        QuoteDataSource ds = findDataSource(dto.getExchange());
        ds.unsubscribe(dto.getSymbol(), dto.getInterval());
        return Result.success();
    }

    @RequiresPermission("quote:source")
    @Operation(summary = "提交历史K线补全任务（异步）")
    @PostMapping("/backfill")
    public Result<String> backfill(@RequestBody @Validated BackfillRequestDTO request) {
        // 校验交易所 REST 客户端存在
        findRestClient(request.getExchange());
        List<KLineInterval> intervals = resolveIntervals(request);

        String taskId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        purgeFinishedTasks();
        BackfillProgress progress = new BackfillProgress(intervals.size());
        progressMap.put(taskId, progress);

        backfillExecutor.submit(() -> runBackfill(taskId, request, intervals, progress));

        return Result.success(taskId);
    }

    @RequiresPermission("quote:source")
    @Operation(summary = "查询补全任务进度")
    @GetMapping("/backfill/progress")
    public Result<Map<String, Object>> backfillProgress(@RequestParam String taskId) {
        purgeFinishedTasks();
        BackfillProgress progress = progressMap.get(taskId);
        if (progress == null) {
            return Result.success(Map.of("status", "not_found"));
        }

        // 先读状态：终态是最后写入的，读到终态时其余字段一定已是最终值
        String status = progress.status;
        Map<String, Object> result = new HashMap<>();
        result.put("status", status);
        result.put("totalIntervals", progress.totalIntervals);
        result.put("completedIntervals", progress.completedIntervals);
        result.put("completedRecords", progress.completedRecords);
        result.put("currentInterval", progress.currentInterval != null ? progress.currentInterval : "");
        result.put("succeededIntervals", List.copyOf(progress.succeeded));
        result.put("failedIntervals", List.copyOf(progress.failed));
        if (progress.errorMessage != null) {
            result.put("errorMessage", progress.errorMessage);
        }
        if (progress.lastError != null) {
            result.put("lastError", progress.lastError);
        }

        return Result.success(result);
    }

    // ==================== 补全逻辑 ====================

    /** 按周期逐个补全；某个周期失败后继续其余周期，有失败则任务整体记为 error。 */
    private void runBackfill(String taskId, BackfillRequestDTO request,
                             List<KLineInterval> intervals, BackfillProgress progress) {
        String status = "error";
        try {
            KLineRestClient client = findRestClient(request.getExchange());
            for (KLineInterval interval : intervals) {
                progress.currentInterval = interval.getCode();
                int before = progress.completedRecords;
                try {
                    backfillSingleInterval(client, request, interval,
                            count -> progress.completedRecords += count);
                    progress.succeeded.add(interval.getCode());
                    log.info("[Backfill] task={} {}:{} {} -> {} records",
                            taskId, request.getExchange(), request.getSymbol(), interval.getCode(),
                            progress.completedRecords - before);
                } catch (Exception e) {
                    log.error("[Backfill] task={} {}:{} {} failed", taskId,
                            request.getExchange(), request.getSymbol(), interval.getCode(), e);
                    progress.failed.add(interval.getCode());
                    progress.lastError = e.getMessage();
                }
                progress.completedIntervals++;
            }
            if (progress.failed.isEmpty()) {
                status = "done";
            } else {
                progress.errorMessage = "失败周期: " + String.join(", ", progress.failed)
                        + "；成功周期: " + (progress.succeeded.isEmpty() ? "无" : String.join(", ", progress.succeeded))
                        + "；最后一个错误: " + progress.lastError;
            }
        } catch (Throwable e) {
            log.error("[Backfill] task={} failed", taskId, e);
            progress.errorMessage = e.getMessage();
        } finally {
            progress.finishedAt = clock.getAsLong();
            progress.status = status;
        }
    }

    /**
     * 单个周期补全：无时间范围时单次拉取最近 N 条；有范围时按缺口（首/中/尾）逐段回填。
     * 请求失败时抛异常。
     */
    private void backfillSingleInterval(KLineRestClient client, BackfillRequestDTO request,
                                        KLineInterval interval, IntConsumer written) {
        int batchLimit = "okx".equalsIgnoreCase(request.getExchange()) ? 300 : 1000;

        if (request.getStartTime() == null || request.getEndTime() == null) {
            int limit = request.getLimit() != null ? request.getLimit() : 500;
            List<KLine> klines = client.fetchKLinesOrThrow(
                    request.getSymbol(), interval,
                    request.getStartTime(), request.getEndTime(),
                    Math.min(limit, batchLimit));
            if (!klines.isEmpty()) {
                written.accept(klineService.saveBatchFillingGapsOnly(klines));
            }
            return;
        }

        quoteBackfillService.fillGapsInRangeOrThrow(
                request.getExchange(), request.getSymbol(), interval,
                request.getStartTime(), request.getEndTime(), written);
    }

    /** 去重并按周期从短到长排列 */
    private static List<KLineInterval> resolveIntervals(BackfillRequestDTO request) {
        List<String> names = request.getIntervals();
        if (names == null || names.isEmpty()) {
            if (request.getInterval() == null) {
                return Arrays.asList(KLineInterval.values());
            }
            names = List.of(request.getInterval());
        }
        EnumSet<KLineInterval> intervals = EnumSet.noneOf(KLineInterval.class);
        for (String name : names) {
            intervals.add(Arrays.stream(KLineInterval.values())
                    .filter(i -> i.name().equals(name))
                    .findFirst()
                    .orElseThrow(() -> new BizException(GlobalError.PARAM_ERROR,
                            "不支持的 K 线周期: " + name + "，可选值: " + Arrays.toString(KLineInterval.values()))));
        }
        // EnumSet 按枚举声明顺序迭代，即从短到长
        return List.copyOf(intervals);
    }

    private void purgeFinishedTasks() {
        long expiredBefore = clock.getAsLong() - FINISHED_RETENTION_MS;
        progressMap.values().removeIf(p -> !"running".equals(p.status) && p.finishedAt < expiredBefore);
    }

    // ==================== 辅助方法 ====================

    private QuoteDataSource findDataSource(String exchange) {
        return dataSources.stream()
                .filter(ds -> exchange.equalsIgnoreCase(ds.exchangeCode()))
                .findFirst()
                .orElseThrow(() -> new BizException(GlobalError.EXCHANGE_CONNECT_ERROR));
    }

    private KLineRestClient findRestClient(String exchange) {
        return restClients.stream()
                .filter(c -> exchange.equalsIgnoreCase(c.exchangeCode()))
                .findFirst()
                .orElseThrow(() -> new BizException(GlobalError.EXCHANGE_CONNECT_ERROR));
    }

    /**
     * 补全任务进度。只由执行它的那个线程写入。
     */
    private static class BackfillProgress {
        volatile String status = "running";
        final int totalIntervals;
        volatile int completedIntervals = 0;
        volatile int completedRecords = 0;
        volatile String currentInterval;
        volatile String errorMessage;
        volatile String lastError;
        volatile long finishedAt;
        final List<String> succeeded = new CopyOnWriteArrayList<>();
        final List<String> failed = new CopyOnWriteArrayList<>();

        BackfillProgress(int totalIntervals) {
            this.totalIntervals = totalIntervals;
        }
    }
}
