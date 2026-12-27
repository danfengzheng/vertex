package com.vertex.service.farb.signal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内存验证：独立子进程以 {@code -Xmx64m} 运行，写入总量明显大于 64MB 的数据后，
 * 新代码流式清理成功；同一数据量下复刻旧写法（全量读堆）OOM —— 证明测试有效。
 */
class FarbSignalPurgeMemoryTest {

    @TempDir
    Path tmpDir;

    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    void newStreamingPurge_succeeds_under64mHeap() throws Exception {
        File dataDir = tmpDir.resolve("new").toFile();
        int code = runProbe("new", dataDir);
        assertEquals(0, code, "new streaming purge should succeed under -Xmx64m");
    }

    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    void oldFullScanPurge_ooms_under64mHeap() throws Exception {
        File dataDir = tmpDir.resolve("old").toFile();
        int code = runProbe("old", dataDir);
        // 旧实现把整类数据读进堆内存，-Xmx64m 下应 OOM（探针以退出码 3 表示）
        assertEquals(3, code, "old full-scan purge should OOM under -Xmx64m (probe exit code 3)");
    }

    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    void mostlyExpiredPurge_succeeds_under64mHeap() throws Exception {
        File dataDir = tmpDir.resolve("mostly").toFile();
        int code = runProbe("mostlyExpired", dataDir);
        // 绝大多数数据已过期（>1M 条），全部删除成功，未过期的（40 条）都还在
        assertEquals(0, code, "mostly-expired purge should succeed under -Xmx64m and leave only unexpired");
    }

    private int runProbe(String mode, File dataDir) throws Exception {
        String javaBin = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        String classpath = System.getProperty("java.class.path");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.add("-Xmx64m");
        cmd.add("-Xss1m");
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(FarbSignalPurgeMemoryProbe.class.getName());
        cmd.add(mode);
        cmd.add(dataDir.getAbsolutePath());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        // 收集输出（避免子进程写满管道阻塞）
        StringBuilder out = new StringBuilder();
        try (var reader = proc.inputReader()) {
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        boolean finished = proc.waitFor(90, TimeUnit.SECONDS);
        assertTrue(finished, "probe did not finish in time: " + out);
        int procCode = proc.exitValue();
        System.out.println("[probe " + mode + "] jvm-exit=" + procCode + "\n" + out);

        // 探针通过输出 PROBE_EXIT_CODE=N 报告语义结果（避免 System.exit 触发 RocksDB 原生线程崩溃）
        for (String line : out.toString().split("\n")) {
            if (line.startsWith("PROBE_EXIT_CODE=")) {
                return Integer.parseInt(line.substring("PROBE_EXIT_CODE=".length()).trim());
            }
        }
        return procCode;
    }
}
