import { request } from '../utils/request';
import type { ApiResponse } from '../types/api';

export interface TradingConfigItem {
  key: string;
  type: 'BOOLEAN' | 'DECIMAL' | 'INTEGER' | 'SECRET' | 'TEXT';
  value: string | null;
  defaultValue: string | null;
  modified: boolean;
  min: string | null;
  max: string | null;
  version: number;
  secretTail: string | null;
  broken: boolean;
}

export interface TradingConfigHistory {
  key: string;
  oldValue: string | null;
  newValue: string | null;
  updateBy: string | null;
  updateTime: string;
}

export interface TradingConfigVO {
  tableReady: boolean;
  /** null = 无法确认 */
  targetLivePositions: number | null;
  items: TradingConfigItem[];
  history: TradingConfigHistory[];
}

export interface TradingConfigChange {
  key: string;
  value?: string;
  reset?: boolean;
  version: number;
}

export const tradingConfigApi = {
  get: () => request.get<ApiResponse<TradingConfigVO>>('/system/trading-config'),
  save: (items: TradingConfigChange[], confirm: boolean) =>
    request.put<ApiResponse<TradingConfigVO>>('/system/trading-config', { items, confirm }),
  testTelegram: () =>
    request.post<ApiResponse<{ success: boolean; message: string }>>('/system/trading-config/test-telegram'),
};
