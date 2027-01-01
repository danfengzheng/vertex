import type { ExchangeAccountVO } from '../../api/trading';

/** 后端返回的全局状态；null = 没取到 */
export type TpMakerStatus = { liveEnabled: boolean; installed: boolean } | null;

const positive = (v: unknown) => v !== undefined && v !== null && v !== '' && Number(v) > 0;
const present = (v: unknown) => v !== undefined && v !== null && v !== '';

/**
 * 实盘止盈挂单开关不能打开的原因（i18n key），可以打开时返回 null。
 * 账户列表还没加载到时不判断账户，避免把已打开的开关误关掉。
 */
export function tpMakerBlockReason(
  values: Record<string, unknown>,
  accounts: ExchangeAccountVO[],
  status: TpMakerStatus,
): string | null {
  if (status && !status.installed) return 'text.strategy.tpMakerNotInstalled';
  if (values.executionMode !== 'LIVE') return 'text.strategy.tpMakerNeedLive';
  if (!values.accountId) return 'text.strategy.tpMakerNeedUsdm';
  const account = accounts.find((a) => a.id === values.accountId);
  if (account && account.marketType !== 'USDM') return 'text.strategy.tpMakerNeedUsdm';
  if (positive(values.takeProfitSize1)) return 'text.strategy.tpMakerNoStaged';
  if (!present(values.takeProfitPct) && !present(values.atrTakeProfitMultiplier)) {
    return 'text.strategy.tpMakerNeedTakeProfit';
  }
  return null;
}

/** 回测页能否勾选挂单止盈：按合约（杠杆大于 1）且单级止盈判断，与实盘/模拟盘无关 */
export function tpMakerBacktestBlockReason(strategy?: {
  leverage?: number | null;
  takeProfitPct?: unknown;
  atrTakeProfitMultiplier?: unknown;
  takeProfitSize1?: unknown;
}): string | null {
  if (!strategy || (strategy.leverage ?? 1) <= 1) return 'text.strategy.tpMakerBacktestNeedFutures';
  if (positive(strategy.takeProfitSize1)) return 'text.strategy.tpMakerNoStaged';
  if (!present(strategy.takeProfitPct) && !positive(strategy.atrTakeProfitMultiplier)) {
    return 'text.strategy.tpMakerNeedTakeProfit';
  }
  return null;
}
