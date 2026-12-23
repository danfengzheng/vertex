/** 4h 毫秒数（UTC 4h 边界就是 epoch 的 4h 整数倍） */
export const H4_MS = 4 * 60 * 60 * 1000;

/** 把毫秒向下对齐到 UTC 4 小时整点（UTC 00:00 / 04:00 / 08:00 / 12:00 / 16:00 / 20:00） */
export function alignDownTo4h(ms: number): number {
  return Math.floor(ms / H4_MS) * H4_MS;
}

/**
 * 回测时间范围自动对齐：
 * - 开始时间向下对齐到 UTC 4h 整点（后端要求 startTime 必须对齐 UTC 4h）
 * - 结束时间是开区间（不包含），同样向下对齐到 UTC 4h 整点，避免取到未走完的 4h K 线
 */
export function alignTimeRange(startMs: number, endMs: number): { startTime: number; endTime: number } {
  // 结束时间不能晚于当前时间：快捷按钮把结束设成“今天 23:59:59”，向下对齐 4h 后可能落在未来，
  // 后端 loadMarketData 要求 5m K 线覆盖到结束时间，会报错。先夹到“不晚于现在”，再对齐。
  const now = Date.now();
  const safeEnd = Math.min(endMs, now);
  return { startTime: alignDownTo4h(startMs), endTime: alignDownTo4h(safeEnd) };
}

/**
 * 策略的止损百分比（8 表示 8%）换算为回测的止损比例（0.08）。
 * 空或 <= 0 表示关闭，返回 null（请求里不传）。
 */
export function stopLossPctToRatio(pct: number | string | null | undefined): number | null {
  if (pct === null || pct === undefined || pct === '') return null;
  const value = Number(pct);
  if (!Number.isFinite(value) || value <= 0) return null;
  return value / 100;
}

/** 取两位以内、去掉多余的 0 的数字字符串，用于输入框初始值 */
export function trimNumber(value: number | null | undefined, digits = 6): string {
  if (value === null || value === undefined || !Number.isFinite(value)) return '-';
  return Number(value.toFixed(digits)).toString();
}
