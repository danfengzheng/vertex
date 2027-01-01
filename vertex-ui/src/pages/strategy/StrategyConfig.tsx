import { useState, useEffect, useRef, type ReactNode } from 'react';
import {
  Table, Button, Space, message, Tag, Modal, Form, Select, Input, Switch,
  InputNumber, Card, Popconfirm, Divider, Tooltip, AutoComplete,
} from 'antd';
import {
  PlusOutlined,
  DeleteOutlined,
  EditOutlined,
  ReloadOutlined,
  ExperimentOutlined,
  SwapOutlined,
  CopyOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import {
  strategyApi,
  StrategyVO,
  StrategyCreateDTO,
  IndicatorType,
  INDICATOR_TYPE_LABELS,
  StrategyType,
} from '../../api/strategy';
import { KLINE_INTERVAL_LABELS, KLineInterval } from '../../api/quote';
import { exchangeAccountApi, ExchangeAccountVO, MarketType } from '../../api/trading';
import { symbolApi, ExchangeSymbolVO } from '../../api/symbol';
import { BacktestPanel } from './BacktestPanel';
import { TpMakerFields } from './TpMakerFields';
import { tpMakerBlockReason, type TpMakerStatus } from './tpMaker';
import { TargetDetailModal } from './TargetDetailModal';
import { TargetBacktestPanel } from './TargetBacktestPanel';

const INTERVAL_OPTIONS = Object.entries(KLINE_INTERVAL_LABELS).map(([value, label]) => ({
  value,
  label,
}));

const INDICATOR_OPTIONS = Object.entries(INDICATOR_TYPE_LABELS).map(([value, label]) => ({
  value,
  label,
}));

/** 硬性过滤器运算符选项 */
const FILTER_OP_OPTIONS = [
  { label: '>', value: 'GT' },
  { label: '≥', value: 'GTE' },
  { label: '<', value: 'LT' },
  { label: '≤', value: 'LTE' },
  { label: '=', value: 'EQ' },
];

/**
 * 硬性过滤器条件适用方向选项
 * 不选（undefined/null）= 双向通用，在复合投票前校验
 * BUY / SELL = 方向专属，在复合投票后校验对应方向信号
 */
const FILTER_APPLY_TO_OPTIONS = [
  { label: '仅买入', value: 'BUY' },
  { label: '仅卖出', value: 'SELL' },
];

/**
 * 根据指标类型和当前参数动态生成数值条件字段候选列表。
 *
 * RSI / MA / EMA / WR 的值键名包含 period（如 rsi36、ma50），
 * 必须与后端 IndicatorResult.values 的实际键名一致，否则数值条件永远匹配不到值。
 */
function getIndicatorValueFields(
  type: IndicatorType | undefined,
  params?: Record<string, unknown>,
): string[] {
  // 从当前指标参数中取 period，没有则用各指标默认值
  const p = (n: number) => (params?.period ? Number(params.period) : n);
  switch (type) {
    case 'RSI':        return [`rsi${p(14)}`];
    case 'MA':         return [`ma${p(20)}`];
    case 'EMA':        return [`ema${p(20)}`];
    case 'WR':         return [`wr${p(14)}`];
    case 'MACD':       return ['macd', 'signal', 'histogram', 'histogramPrev', 'histogramDelta'];
    case 'BOLL':       return ['upper', 'middle', 'lower', 'stdDev'];
    case 'KDJ':        return ['k', 'd', 'j', 'kPrev', 'dPrev'];
    case 'ATR':        return ['atr', 'atrPercent'];
    case 'VWAP':       return ['vwap', 'deviation'];
    case 'STOCH_RSI':  return ['stochRsiK', 'stochRsiD', 'stochRsiKPrev', 'stochRsiDPrev'];
    case 'SAR':        return ['sar', 'trend'];
    case 'ADX':        return ['adx', 'plusDi', 'minusDi'];
    case 'SUPERTREND': return ['trend', 'prevTrend', 'superTrend', 'upperBand', 'lowerBand'];
    case 'VOL_CONFIRM':return ['volRatio', 'currentVolume', 'avgVolume'];
    case 'OBV':        return ['obv', 'obvSignal'];
    case 'DIVERGENCE': return [
      'bearishDivergence', 'bullishDivergence',
      'bearishDivergenceForming', 'bullishDivergenceForming',
      'bearishPressure', 'bullishPressure',
    ];
    default:           return [];
  }
}

/**
 * 投票模式下的买入 / 卖出条件列表（可复用于入场 & 出场指标）
 * 满足全部条件时投 BUY / SELL 票；不配置时回退到指标内部 suggestion 逻辑。
 */
const VotingConditionsList = ({
  listName,
  conditionType,
  fieldOptions,
}: {
  listName: (string | number)[];
  conditionType: 'buy' | 'sell';
  fieldOptions: string[];
}) => {
  const { t } = useTranslation();
  return (
    <Form.List name={listName}>
      {(condFields, { add: addCond, remove: removeCond }) => (
        <>
          {condFields.map((condField) => (
            <Space key={condField.key} style={{ marginBottom: 6, display: 'flex' }} align="center">
              <Form.Item name={[condField.name, 'field']} noStyle>
                <AutoComplete
                  style={{ width: 160 }}
                  placeholder={t('placeholder.strategy.filterField')}
                  options={fieldOptions.map((f) => ({ value: f }))}
                  filterOption={(input, opt) =>
                    (opt?.value ?? '').toLowerCase().includes(input.toLowerCase())
                  }
                />
              </Form.Item>
              <Form.Item name={[condField.name, 'op']} noStyle initialValue="GTE">
                <Select style={{ width: 70 }} options={FILTER_OP_OPTIONS} />
              </Form.Item>
              <Form.Item name={[condField.name, 'threshold']} noStyle>
                <InputNumber style={{ width: 100 }} placeholder="0" step={0.1} />
              </Form.Item>
              <Button
                type="link"
                danger
                size="small"
                onClick={() => removeCond(condField.name)}
              >
                {t('common.delete')}
              </Button>
            </Space>
          ))}
          {condFields.length === 0 && (
            <div style={{ color: '#999', fontSize: 12, marginBottom: 6 }}>
              {t(conditionType === 'buy'
                ? 'text.strategy.buyConditionsEmpty'
                : 'text.strategy.sellConditionsEmpty')}
            </div>
          )}
          <Button
            size="small"
            type="dashed"
            onClick={() => addCond({ op: 'GTE' })}
            icon={<PlusOutlined />}
          >
            {t(conditionType === 'buy'
              ? 'text.strategy.addBuyCondition'
              : 'text.strategy.addSellCondition')}
          </Button>
        </>
      )}
    </Form.List>
  );
};

/** 根据指标类型渲染参数字段 */
const IndicatorParamsFields = ({
  type,
  prefix,
}: {
  type: IndicatorType | undefined;
  prefix: (number | string)[];
}) => {
  const { t } = useTranslation();

  if (!type) return null;

  switch (type) {
    case 'MA':
    case 'EMA':
      return (
        <Form.Item
          name={[...prefix, 'params', 'period']}
          label={t('text.strategy.period')}
          initialValue={20}
          rules={[{ required: true }]}
        >
          <InputNumber min={2} max={500} style={{ width: 120 }} />
        </Form.Item>
      );
    case 'RSI':
      return (
        <Form.Item
          name={[...prefix, 'params', 'period']}
          label={t('text.strategy.period')}
          initialValue={14}
          rules={[{ required: true }]}
        >
          <InputNumber min={2} max={100} style={{ width: 120 }} />
        </Form.Item>
      );
    case 'MACD':
      return (
        <Space>
          <Form.Item
            name={[...prefix, 'params', 'fast']}
            label={t('text.strategy.fast')}
            initialValue={12}
            rules={[{ required: true }]}
          >
            <InputNumber min={2} max={100} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'slow']}
            label={t('text.strategy.slow')}
            initialValue={26}
            rules={[{ required: true }]}
          >
            <InputNumber min={2} max={100} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'signal']}
            label={t('text.strategy.signalLine')}
            initialValue={9}
            rules={[{ required: true }]}
          >
            <InputNumber min={2} max={50} style={{ width: 80 }} />
          </Form.Item>
        </Space>
      );
    case 'BOLL':
      return (
        <Space>
          <Form.Item
            name={[...prefix, 'params', 'period']}
            label={t('text.strategy.period')}
            initialValue={20}
            rules={[{ required: true }]}
          >
            <InputNumber min={5} max={100} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'multiplier']}
            label={t('text.strategy.multiplier')}
            initialValue={2.0}
            rules={[{ required: true }]}
          >
            <InputNumber min={0.5} max={5} step={0.1} style={{ width: 80 }} />
          </Form.Item>
        </Space>
      );
    case 'KDJ':
      return (
        <Space>
          <Form.Item
            name={[...prefix, 'params', 'rsvPeriod']}
            label={t('text.strategy.rsvPeriod')}
            initialValue={9}
            rules={[{ required: true }]}
          >
            <InputNumber min={2} max={50} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'kPeriod']}
            label={t('text.strategy.kLine')}
            initialValue={3}
            rules={[{ required: true }]}
          >
            <InputNumber min={1} max={20} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'dPeriod']}
            label={t('text.strategy.dLine')}
            initialValue={3}
            rules={[{ required: true }]}
          >
            <InputNumber min={1} max={20} style={{ width: 80 }} />
          </Form.Item>
        </Space>
      );
    case 'ATR':
      return (
        <Form.Item
          name={[...prefix, 'params', 'period']}
          label={t('text.strategy.period')}
          initialValue={14}
          rules={[{ required: true }]}
        >
          <InputNumber min={2} max={100} style={{ width: 120 }} />
        </Form.Item>
      );
    case 'VWAP':
      return (
        <Form.Item
          name={[...prefix, 'params', 'deviationPct']}
          label={t('text.strategy.deviationPct')}
          initialValue={0.2}
          tooltip={t('text.strategy.deviationPctTip')}
        >
          <InputNumber min={0.05} max={5} step={0.05} style={{ width: 130 }} addonAfter="%" />
        </Form.Item>
      );
    case 'STOCH_RSI':
      return (
        <Space wrap>
          <Form.Item
            name={[...prefix, 'params', 'rsiPeriod']}
            label={t('text.strategy.rsiPeriod')}
            initialValue={14}
            rules={[{ required: true }]}
          >
            <InputNumber min={2} max={50} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'stochPeriod']}
            label={t('text.strategy.stochPeriod')}
            initialValue={14}
            rules={[{ required: true }]}
          >
            <InputNumber min={2} max={50} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'kSmooth']}
            label={t('text.strategy.kSmooth')}
            initialValue={3}
            rules={[{ required: true }]}
          >
            <InputNumber min={1} max={20} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'dSmooth']}
            label={t('text.strategy.dSmooth')}
            initialValue={3}
            rules={[{ required: true }]}
          >
            <InputNumber min={1} max={20} style={{ width: 80 }} />
          </Form.Item>
        </Space>
      );
    case 'WR':
      return (
        <Form.Item
          name={[...prefix, 'params', 'period']}
          label={t('text.strategy.period')}
          initialValue={14}
          rules={[{ required: true }]}
        >
          <InputNumber min={2} max={100} style={{ width: 120 }} />
        </Form.Item>
      );
    case 'SAR':
      return (
        <Space wrap>
          <Form.Item
            name={[...prefix, 'params', 'afStart']}
            label={t('text.strategy.afStart')}
            initialValue={0.02}
            rules={[{ required: true }]}
          >
            <InputNumber min={0.01} max={0.05} step={0.01} style={{ width: 100 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'afStep']}
            label={t('text.strategy.afStep')}
            initialValue={0.02}
            rules={[{ required: true }]}
          >
            <InputNumber min={0.01} max={0.04} step={0.01} style={{ width: 100 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'afMax']}
            label={t('text.strategy.afMax')}
            initialValue={0.2}
            rules={[{ required: true }]}
          >
            <InputNumber min={0.1} max={0.4} step={0.05} style={{ width: 100 }} />
          </Form.Item>
        </Space>
      );
    case 'ADX':
      return (
        <Space>
          <Form.Item
            name={[...prefix, 'params', 'period']}
            label={t('text.strategy.period')}
            initialValue={14}
            rules={[{ required: true }]}
          >
            <InputNumber min={7} max={30} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'trendThreshold']}
            label={t('text.strategy.trendThreshold')}
            initialValue={25}
            rules={[{ required: true }]}
          >
            <InputNumber min={15} max={40} style={{ width: 80 }} />
          </Form.Item>
        </Space>
      );
    case 'SUPERTREND':
      return (
        <Space>
          <Form.Item
            name={[...prefix, 'params', 'period']}
            label={t('text.strategy.period')}
            initialValue={10}
            rules={[{ required: true }]}
          >
            <InputNumber min={5} max={30} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'multiplier']}
            label={t('text.strategy.multiplier')}
            initialValue={3.0}
            rules={[{ required: true }]}
          >
            <InputNumber min={1.0} max={6.0} step={0.5} style={{ width: 80 }} />
          </Form.Item>
        </Space>
      );
    case 'VOL_CONFIRM':
      return (
        <Space wrap>
          <Form.Item
            name={[...prefix, 'params', 'period']}
            label={t('text.strategy.period')}
            initialValue={20}
            rules={[{ required: true }]}
          >
            <InputNumber min={5} max={50} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'volMultiplier']}
            label={t('text.strategy.volMultiplier')}
            initialValue={1.5}
            rules={[{ required: true }]}
          >
            <InputNumber min={1.0} max={3.0} step={0.1} style={{ width: 80 }} />
          </Form.Item>
          <span style={{ color: '#888', fontSize: 12 }}>
            {t('text.strategy.volConfirmInfo')}
          </span>
        </Space>
      );
    case 'OBV':
      return (
        <Space wrap>
          <Form.Item
            name={[...prefix, 'params', 'signalPeriod']}
            label={t('text.strategy.signalPeriod')}
            initialValue={10}
            rules={[{ required: true }]}
          >
            <InputNumber min={3} max={30} style={{ width: 80 }} />
          </Form.Item>
          <span style={{ color: '#888', fontSize: 12 }}>
            {t('text.strategy.obvInfo')}
          </span>
        </Space>
      );
    case 'DIVERGENCE':
      return (
        <Space wrap>
          <Form.Item
            name={[...prefix, 'params', 'lookback']}
            label={t('text.strategy.lookback')}
            initialValue={20}
            tooltip={t('text.strategy.lookbackTip')}
          >
            <InputNumber min={10} max={100} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'rsiPeriod']}
            label={t('text.strategy.rsiPeriod')}
            initialValue={14}
          >
            <InputNumber min={2} max={50} style={{ width: 80 }} />
          </Form.Item>
          <Form.Item
            name={[...prefix, 'params', 'swingStrength']}
            label={t('text.strategy.swingStrength')}
            initialValue={2}
            tooltip={t('text.strategy.swingStrengthTip')}
          >
            <InputNumber min={1} max={5} style={{ width: 80 }} />
          </Form.Item>
          <span style={{ color: '#888', fontSize: 12 }}>
            {t('text.strategy.divergenceInfo')}
          </span>
        </Space>
      );
    default:
      return null;
  }
};

export const StrategyConfig = () => {
  const { t } = useTranslation();
  const [strategies, setStrategies] = useState<StrategyVO[]>([]);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(false);
  const [pageNum, setPageNum] = useState(1);
  const [pageSize, setPageSize] = useState(10);

  // 弹窗
  const [modalVisible, setModalVisible] = useState(false);
  const [modalLoading, setModalLoading] = useState(false);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editingRecord, setEditingRecord] = useState<StrategyVO | null>(null);
  const [form] = Form.useForm();
  // 表单当前选择的策略类型（SIGNAL=指标信号，TARGET=4h 趋势分档）
  const [formStrategyType, setFormStrategyType] = useState<StrategyType>('SIGNAL');
  // 切换到 TARGET 前暂存与 SIGNAL 共用的字段，切回 SIGNAL 时恢复，避免来回切换丢失输入
  const signalOverlapBackup = useRef<Record<string, unknown> | null>(null);

  // 指标配置联动
  const [indicatorTypes, setIndicatorTypes] = useState<(IndicatorType | undefined)[]>([]);
  const [hardFilters, setHardFilters] = useState<boolean[]>([]);
  // 出场指标配置联动
  const [exitIndicatorTypes, setExitIndicatorTypes] = useState<(IndicatorType | undefined)[]>([]);
  const [exitHardFilters, setExitHardFilters] = useState<boolean[]>([]);

  // 自动交易
  const [autoTradeEnabled, setAutoTradeEnabled] = useState(false);
  const [positionSizingMode, setPositionSizingMode] = useState<string>('FIXED');
  const [targetLiveEnabled, setTargetLiveEnabled] = useState(false);
  const [tpMakerStatus, setTpMakerStatus] = useState<TpMakerStatus>(null);
  // 跟随表单值：编辑已有实盘策略、重置表单时都要正确
  const executionMode = Form.useWatch('executionMode', form);
  const [accounts, setAccounts] = useState<ExchangeAccountVO[]>([]);
  const [selectedAccountMarketType, setSelectedAccountMarketType] = useState<MarketType | null>(null);

  // 回测
  const [backtestVisible, setBacktestVisible] = useState(false);
  const [backtestStrategy, setBacktestStrategy] = useState<StrategyVO | null>(null);
  // 4h 趋势分档策略：档位详情弹窗、分档回测面板
  const [detailVisible, setDetailVisible] = useState(false);
  const [detailStrategy, setDetailStrategy] = useState<StrategyVO | null>(null);
  const [targetBacktestVisible, setTargetBacktestVisible] = useState(false);
  const [targetBacktestStrategy, setTargetBacktestStrategy] = useState<StrategyVO | null>(null);

  // 只列合约账户（TARGET 策略只能关联合约账户）
  const futuresAccounts = accounts.filter((a) => a.marketType !== 'SPOT');

  // 币对下拉
  const [symbolOptions, setSymbolOptions] = useState<{ label: string; value: string }[]>([]);
  const [symbolsLoading, setSymbolsLoading] = useState(false);

  const fetchSymbolsByExchange = async (exchange: string) => {
    if (!exchange) {
      setSymbolOptions([]);
      return;
    }
    setSymbolsLoading(true);
    try {
      const res = await symbolApi.list(exchange);
      if (res.data) {
        // 按 canonical symbol 去重，保留各市场类型中第一个出现的
        const seen = new Set<string>();
        const opts = (res.data as ExchangeSymbolVO[])
          .filter((s) => !seen.has(s.symbol) && seen.add(s.symbol))
          .map((s) => ({ label: s.symbol, value: s.symbol }));
        setSymbolOptions(opts);
      }
    } catch {
      // silent — 下拉加载失败不影响手动输入
      setSymbolOptions([]);
    } finally {
      setSymbolsLoading(false);
    }
  };

  const loadAccounts = async () => {
    try {
      const res = await exchangeAccountApi.list();
      if (res.code === 200) {
        setAccounts(res.data || []);
      }
    } catch {
      // silent
    }
  };

  const loadData = async () => {
    setLoading(true);
    try {
      const response = await strategyApi.page({ pageNum, pageSize });
      if (response.code === 200) {
        setStrategies(response.data.records);
        setTotal(response.data.total ?? 0);
      }
    } catch {
      message.error(t('message.strategy.loadFailed'));
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    loadData();
  }, [pageNum, pageSize]);

  useEffect(() => {
    loadAccounts();
    strategyApi.targetLiveStatus()
      .then((res) => setTargetLiveEnabled(!!res.data?.enabled))
      .catch(() => setTargetLiveEnabled(false));
    strategyApi.tpMakerStatus()
      .then((res) => setTpMakerStatus(res.data ?? null))
      .catch(() => setTpMakerStatus(null));
  }, []);

  const handleCreate = () => {
    setEditingId(null);
    setEditingRecord(null);
    signalOverlapBackup.current = null;
    setFormStrategyType('SIGNAL');
    form.resetFields();
    form.setFieldsValue({
      strategyType: 'SIGNAL',
      indicatorConfigs: [{}], exitIndicatorConfigs: [], autoTrade: 0, positionSizing: 'FIXED',
    });
    setIndicatorTypes([undefined]);
    setHardFilters([false]);
    setExitIndicatorTypes([]);
    setExitHardFilters([]);
    setAutoTradeEnabled(false);
    setPositionSizingMode('FIXED');
    // 预加载默认交易所（binance）的币对
    fetchSymbolsByExchange('binance');
    setModalVisible(true);
  };

  const handleEdit = (record: StrategyVO) => {
    setEditingId(record.id);
    setEditingRecord(record);
    signalOverlapBackup.current = null;
    // 后端没返回 strategyType（历史数据）时按 SIGNAL
    const recordType: StrategyType = record.strategyType === 'TARGET' ? 'TARGET' : 'SIGNAL';
    setFormStrategyType(recordType);
    // 预加载该策略对应交易所的币对选项
    fetchSymbolsByExchange(record.exchange);
    // 先更新所有 UI 状态，让条件渲染（filterConditions Form.List）在正确的 hardFilters 下挂载
    const entryConfigs = record.indicatorConfigs ?? [];
    setIndicatorTypes(entryConfigs.map((c) => c.indicatorType));
    setHardFilters(entryConfigs.map((c) => !!c.hardFilter));
    const exitConfigs = record.exitIndicatorConfigs ?? [];
    setExitIndicatorTypes(exitConfigs.map((c) => c.indicatorType));
    setExitHardFilters(exitConfigs.map((c) => !!c.hardFilter));
    setAutoTradeEnabled(record.autoTrade === 1);
    setPositionSizingMode(record.positionSizing || 'FIXED');
    // 更新已选账户的市场类型
    if (record.accountId) {
      const acct = accounts.find((a) => a.id === record.accountId);
      setSelectedAccountMarketType(acct?.marketType || null);
    } else {
      setSelectedAccountMarketType(null);
    }
    // 立即 reset 清空旧表单数据，再打开弹窗
    form.resetFields();
    setModalVisible(true);
    // 延迟到下一个 tick：等 React 以最新 hardFilters 重新渲染，
    // 使 filterConditions Form.List 已挂载后再填充值，
    // 避免嵌套 Form.List 在挂载前被 setFieldsValue 写入而丢失数据。
    setTimeout(() => {
      form.setFieldsValue({
        name: record.name,
        description: record.description,
        strategyType: recordType,
        exchange: record.exchange,
        symbol: record.symbol,
        interval: record.interval,
        // 将 filterConditions 中 applyTo: null 转为 undefined，让 Select 显示占位符
        indicatorConfigs: record.indicatorConfigs.map((config) => ({
          ...config,
          filterConditions: config.filterConditions?.map((fc) => ({
            ...fc,
            applyTo: fc.applyTo ?? undefined,
          })),
        })),
        exitIndicatorConfigs: (record.exitIndicatorConfigs ?? []).map((config) => ({
          ...config,
          filterConditions: config.filterConditions?.map((fc) => ({
            ...fc,
            applyTo: fc.applyTo ?? undefined,
          })),
        })),
        maxHoldingBars: record.maxHoldingBars ?? undefined,
        autoTrade: record.autoTrade ?? 0,
        minSignalStrength: record.minSignalStrength,
        tradeMode: record.tradeMode,
        executionMode: record.executionMode,
        accountId: record.accountId,
        positionSizing: record.positionSizing || 'FIXED',
        capitalBase: record.capitalBase || 'AVAILABLE',
        tradeQuantity: record.tradeQuantity,
        positionRatio: record.positionRatio,
        initialCapital: record.initialCapital,
        stopLossPct: record.stopLossPct,
        takeProfitPct: record.takeProfitPct,
        tpMakerEnabled: !!record.tpMakerEnabled,
        tpMakerFeeRate: record.tpMakerFeeRate ?? undefined,
        feeRate: record.feeRate,
        leverage: record.leverage || 1,
        marginType: record.marginType || 'ISOLATED',
        atrStopMultiplier: record.atrStopMultiplier,
        atrTakeProfitMultiplier: record.atrTakeProfitMultiplier,
        initialStopMultiplier: record.initialStopMultiplier,
        breakevenActivationMultiplier: record.breakevenActivationMultiplier,
        trailingActivationMultiplier: record.trailingActivationMultiplier,
        trailingDistanceMultiplier: record.trailingDistanceMultiplier,
        atrInterval: record.atrInterval ?? undefined,
        trailingDropPct: record.trailingDropPct,
        superTrendSlOffsetPct: record.superTrendSlOffsetPct,
        exitOnOppositeVoteRatio: record.exitOnOppositeVoteRatio,
        pauseOnStopLoss: record.pauseOnStopLoss === 1,
        // EMA_TRAIL 动态止损（4 参数）
        emaTrailPeriod: record.emaTrailPeriod,
        emaTrailLookback: record.emaTrailLookback,
        emaTrailBufferPct: record.emaTrailBufferPct,
        emaTrailingEnabled: record.emaTrailingEnabled ?? 1,
        // 分阶段止盈
        takeProfitPct1: record.takeProfitPct1,
        takeProfitSize1: record.takeProfitSize1,
        takeProfitPct2: record.takeProfitPct2,
        takeProfitSize2: record.takeProfitSize2,
        takeProfitPct3: record.takeProfitPct3,
        takeProfitSize3: record.takeProfitSize3,
        moveStopToBreakevenAfterStage: record.moveStopToBreakevenAfterStage ?? 0,
      });
    }, 0);
  };

  /**
   * 切换策略类型：
   * - 切到 4h 趋势分档：填入默认值（仓位 0.26、杠杆 2、手续费 0.0005、止损 8、初始资金 10000），
   *   账户只保留合约账户；隐藏的 SIGNAL 字段不会被带入 TARGET 提交（提交时显式构造）。
   * - 切回指标信号：恢复切换前暂存的共用字段。
   */
  const handleStrategyTypeChange = (type: StrategyType) => {
    setFormStrategyType(type);
    if (type === 'TARGET') {
      signalOverlapBackup.current = {
        positionRatio: form.getFieldValue('positionRatio'),
        leverage: form.getFieldValue('leverage'),
        marginType: form.getFieldValue('marginType'),
        feeRate: form.getFieldValue('feeRate'),
        stopLossPct: form.getFieldValue('stopLossPct'),
        initialCapital: form.getFieldValue('initialCapital'),
        accountId: form.getFieldValue('accountId'),
      };
      const currentAccountId = form.getFieldValue('accountId');
      const currentIsFutures = !!accounts.find(
        (a) => a.id === currentAccountId && a.marketType !== 'SPOT',
      );
      form.setFieldsValue({
        positionRatio: 0.26,
        leverage: 2,
        marginType: 'ISOLATED',
        feeRate: 0.0005,
        stopLossPct: 8,
        initialCapital: 10000,
        accountId: currentIsFutures ? currentAccountId : undefined,
      });
    } else if (signalOverlapBackup.current) {
      form.setFieldsValue(signalOverlapBackup.current);
      signalOverlapBackup.current = null;
    }
  };

  /** 构造 TARGET 提交内容：固定字段写死，所有隐藏/不允许的字段显式 null/0，绝不带出旧值 */
  const buildTargetPayload = (values: Record<string, unknown>, id: string | null) => {
    const stopLossPct = values.stopLossPct === undefined || values.stopLossPct === null || values.stopLossPct === ''
      ? null
      : values.stopLossPct;
    const payload: Record<string, unknown> = {
      strategyType: 'TARGET',
      name: values.name,
      description: values.description,
      exchange: values.exchange,
      symbol: values.symbol,
      // 固定：周期 4h、模拟盘、自动执行、按资金比例、无指标、无出场指标
      interval: 'H4',
      executionMode: values.executionMode ?? 'PAPER',
      tradeMode: 'AUTO',
      positionSizing: 'PERCENT',
      // 实盘按总权益（marginBalance）下单；模拟盘此字段不影响
      capitalBase: 'EQUITY',
      indicatorConfigs: [],
      exitIndicatorConfigs: [],
      accountId: values.accountId,
      initialCapital: values.initialCapital,
      positionRatio: values.positionRatio,
      leverage: values.leverage,
      marginType: values.marginType,
      feeRate: values.feeRate,
      // 止损百分比（8 = 8%，0 或空为关闭）
      stopLossPct,
      autoTrade: values.autoTrade ?? 0,
      // 以下字段 TARGET 不允许配置，显式清空（防止编辑时带入旧值或切换类型时残留）
      minSignalStrength: null,
      tradeQuantity: null,
      takeProfitPct: null,
      takeProfitPct1: null,
      takeProfitSize1: null,
      takeProfitPct2: null,
      takeProfitSize2: null,
      takeProfitPct3: null,
      takeProfitSize3: null,
      moveStopToBreakevenAfterStage: 0,
      atrStopMultiplier: null,
      atrTakeProfitMultiplier: null,
      initialStopMultiplier: null,
      breakevenActivationMultiplier: null,
      trailingActivationMultiplier: null,
      trailingDistanceMultiplier: null,
      atrInterval: null,
      trailingDropPct: null,
      superTrendSlOffsetPct: null,
      exitOnOppositeVoteRatio: null,
      pauseOnStopLoss: false,
      maxHoldingBars: null,
      emaTrailPeriod: null,
      emaTrailLookback: null,
      emaTrailBufferPct: null,
      // 0 = 不启用 EMA 移动止损（数据库该列默认值是 1，必须显式传 0，否则新建后无法启用）
      emaTrailingEnabled: 0,
    };
    if (id) payload.id = id;
    return payload;
  };

  const handleDelete = async (id: string) => {
    try {
      await strategyApi.delete(id);
      message.success(t('message.strategy.deleteSuccess'));
      loadData();
    } catch {
      message.error(t('message.common.deleteFailed'));
    }
  };

  const handleCopy = async (record: StrategyVO) => {
    try {
      const res = await strategyApi.copy(record.id);
      if (res.data) {
        // 复制成功后刷新列表，再拉取新策略详情并打开编辑弹窗
        await loadData();
        const detail = await strategyApi.getById(res.data);
        if (detail.data) {
          handleEdit(detail.data);
          message.success(t('message.strategy.copySuccess'));
        }
      }
    } catch {
      message.error(t('message.strategy.copyFailed'));
    }
  };

  const handleToggleEnabled = async (record: StrategyVO) => {
    try {
      if (record.enabled === 1) {
        await strategyApi.disable(record.id);
        message.success(t('message.strategy.disableSuccess'));
        loadData();
        return;
      }
      // 启用实盘 TARGET 前弹窗确认（账户双向持仓、两腿杠杆/保证金一致、按总权益下单）
      if (record.strategyType === 'TARGET' && record.executionMode === 'LIVE') {
        Modal.confirm({
          title: t('text.strategy.targetLiveConfirmTitle'),
          content: t('text.strategy.targetLiveConfirmContent'),
          okText: t('common.confirm'),
          cancelText: t('common.cancel'),
          onOk: async () => {
            try {
              await strategyApi.enable(record.id);
              message.success(t('message.strategy.enableAndSubscribed'));
              loadData();
            } catch {
              // 失败原因由请求拦截器提示；这里不再抛出，让确认框关闭
            }
          },
        });
        return;
      }
      await strategyApi.enable(record.id);
      message.success(t('message.strategy.enableAndSubscribed'));
      loadData();
    } catch {
      message.error(t('message.strategy.loadFailed'));
    }
  };

  /** 保存 TARGET 编辑；后端要求确认（会立即平仓或取不到价）时弹框，确认后带标志再提交 */
  const saveTargetUpdate = async (payload: Record<string, unknown>) => {
    const res = await strategyApi.update(payload as unknown as Parameters<typeof strategyApi.update>[0]);
    const result = res.data;
    if (result?.confirmRequired) {
      const params = { price: String(result.currentPrice), stop: String(result.stopLoss) };
      Modal.confirm({
        title: t('text.strategy.stopTriggerConfirmTitle'),
        content: result.currentPrice == null
          ? t('text.strategy.stopNoPriceConfirmContent', params)
          : t('text.strategy.stopTriggerConfirmContent', params),
        okText: t('common.confirm'),
        cancelText: t('common.cancel'),
        okButtonProps: { danger: true },
        onOk: async () => {
          try {
            await saveTargetUpdate({ ...payload, confirmStopTrigger: true });
          } catch {
            // 失败原因由请求拦截器提示；不再抛出，让确认框关闭
          }
        },
      });
      return;
    }
    if (!result?.stopUpdated) {
      message.success(t('message.strategy.updateSuccess'));
    } else if (result.stopLoss == null) {
      message.success(t('message.strategy.stopCleared'));
    } else {
      message.success(t('message.strategy.stopUpdated', { stop: String(result.stopLoss) }));
    }
    setModalVisible(false);
    loadData();
  };

  const handleSubmit = async () => {
    try {
      const values = await form.validateFields();
      setModalLoading(true);

      if (values.strategyType === 'TARGET') {
        const payload = buildTargetPayload(values as Record<string, unknown>, editingId);
        // TARGET 不支持止盈挂单：从信号策略改过来时一并关掉
        if (editingId && editingRecord?.tpMakerEnabled) payload.tpMakerEnabled = false;
        if (editingId) {
          await saveTargetUpdate(payload);
          return;
        }
        await strategyApi.create(payload as unknown as StrategyCreateDTO);
        message.success(t('message.strategy.createSuccess'));
        setModalVisible(false);
        loadData();
        return;
      }

      // ── SIGNAL 策略：与改动前完全一致 ──────────────────────────
      // 表单新增的 strategyType 不放进 SIGNAL 的提交内容（编辑时只有从 TARGET 改回 SIGNAL 才显式发送）
      const signalValues: Record<string, unknown> = { ...(values as Record<string, unknown>) };
      delete signalValues.strategyType;
      // 开关置灰时界面显示为关：原来开着的就明确关掉，否则不发送（后端按不修改处理）。
      // 输入框没渲染时（自动交易关闭）validateFields 不返回该字段，同样不修改
      if ('tpMakerEnabled' in signalValues
          && tpMakerBlockReason(form.getFieldsValue(true), accounts, tpMakerStatus)) {
        if (editingRecord?.tpMakerEnabled) signalValues.tpMakerEnabled = false;
        else delete signalValues.tpMakerEnabled;
        delete signalValues.tpMakerFeeRate;
      }
      const convertingFromTarget = !!editingId && editingRecord?.strategyType === 'TARGET';
      if (editingId) {
        // 可清空的数字字段：用户清空输入后值为 undefined，JSON.stringify 会将其忽略，
        // 导致后端收不到 null 从而无法清空数据库中的旧值。
        // 这里显式将 undefined 转为 null，确保后端能识别用户的"清空"意图。
        // 自动交易关闭时止损止盈等输入框不渲染，validateFields 不返回它们，
        // 必须从表单里取回已载入的值，不能当作清空。
        const CLEARABLE_FIELDS = [
          'minSignalStrength', 'stopLossPct', 'takeProfitPct',
          'feeRate', 'atrStopMultiplier', 'atrTakeProfitMultiplier',
          'initialStopMultiplier', 'breakevenActivationMultiplier',
          'trailingActivationMultiplier', 'trailingDistanceMultiplier',
          'atrInterval', 'maxHoldingBars', 'trailingDropPct', 'superTrendSlOffsetPct',
          'exitOnOppositeVoteRatio',
          'emaTrailPeriod', 'emaTrailLookback', 'emaTrailBufferPct', 'emaTrailingEnabled',
          'takeProfitPct1', 'takeProfitSize1',
          'takeProfitPct2', 'takeProfitSize2',
          'takeProfitPct3', 'takeProfitSize3',
          'moveStopToBreakevenAfterStage',
        ] as const;
        const payload: Record<string, unknown> = { id: editingId, ...signalValues };
        if (convertingFromTarget) payload.strategyType = 'SIGNAL';
        CLEARABLE_FIELDS.forEach((key) => {
          if (payload[key] === undefined) payload[key] = form.getFieldValue(key) ?? null;
        });
        await strategyApi.update(payload as unknown as Parameters<typeof strategyApi.update>[0]);
        message.success(t('message.strategy.updateSuccess'));
      } else {
        await strategyApi.create(signalValues as unknown as StrategyCreateDTO);
        message.success(t('message.strategy.createSuccess'));
      }
      setModalVisible(false);
      loadData();
    } catch {
      // validation error
    } finally {
      setModalLoading(false);
    }
  };

  const columns = [
    {
      title: t('text.strategy.name'),
      dataIndex: 'name',
      key: 'name',
      render: (text: string) => <span style={{ fontWeight: 600 }}>{text}</span>,
    },
    {
      title: t('text.strategy.exchange'),
      dataIndex: 'exchange',
      key: 'exchange',
      render: (text: string) => <span style={{ textTransform: 'uppercase' as const }}>{text}</span>,
    },
    {
      title: t('text.strategy.symbol'),
      dataIndex: 'symbol',
      key: 'symbol',
    },
    {
      title: t('text.strategy.interval'),
      dataIndex: 'interval',
      key: 'interval',
      render: (val: KLineInterval) => KLINE_INTERVAL_LABELS[val] || val,
    },
    {
      title: t('text.strategy.strategyType'),
      key: 'strategyType',
      width: 130,
      render: (_: unknown, record: StrategyVO) => (
        record.strategyType === 'TARGET'
          ? <Tag color="purple">{t('text.strategy.strategyTypeTarget')}</Tag>
          : <Tag>{t('text.strategy.strategyTypeSignal')}</Tag>
      ),
    },
    {
      title: t('text.strategy.indicators'),
      key: 'indicators',
      render: (_: unknown, record: StrategyVO) => (
        record.strategyType === 'TARGET' ? (
          <Tag color="blue">{t('text.strategy.targetIndicators')}</Tag>
        ) : (
          <Space>
            {record.indicatorConfigs?.map((c, i) => (
              <Tag key={i} color="blue">{c.indicatorType}</Tag>
            ))}
          </Space>
        )
      ),
    },
    {
      title: t('text.strategy.enabled'),
      key: 'enabled',
      render: (_: unknown, record: StrategyVO) => {
        const isPaused = record.tradingPausedUntil
          && new Date(record.tradingPausedUntil) > new Date();
        return (
          <Space direction="vertical" size={2}>
            <Switch
              checked={record.enabled === 1}
              onChange={() => handleToggleEnabled(record)}
              checkedChildren={t('common.enabled')}
              unCheckedChildren={t('common.disabled')}
            />
            {isPaused && (
              <Tooltip title={(() => {
                const d = new Date(record.tradingPausedUntil!);
                const local = d.toLocaleString(undefined, { hour12: false });
                const tz = Intl.DateTimeFormat().resolvedOptions().timeZone;
                return `${t('text.trading.stopLossPaused')}: ${local} (${tz})`;
              })()}>
                <Tag color="orange" style={{ fontSize: 11 }}>🔒 {t('text.trading.paused')}</Tag>
              </Tooltip>
            )}
          </Space>
        );
      },
    },
    {
      title: t('text.trading.autoTrade'),
      key: 'autoTrade',
      width: 100,
      render: (_: unknown, record: StrategyVO) => (
        record.autoTrade === 1 ? (
          <Tooltip title={`${record.tradeMode || '-'} / ${record.executionMode || '-'}`}>
            <Tag color="green" icon={<SwapOutlined />}>{t('common.enabled')}</Tag>
          </Tooltip>
        ) : (
          <Tag>{t('common.disabled')}</Tag>
        )
      ),
    },
    {
      title: t('common.createTime'),
      dataIndex: 'createTime',
      key: 'createTime',
      width: 180,
    },
    {
      title: t('common.operation'),
      key: 'action',
      width: 460,
      fixed: 'right' as const,
      render: (_: unknown, record: StrategyVO) => (
        <Space>
          <Button type="link" icon={<EditOutlined />} onClick={() => handleEdit(record)}>
            {t('common.edit')}
          </Button>
          <Button type="link" icon={<CopyOutlined />} onClick={() => handleCopy(record)}>
            {t('common.copy')}
          </Button>
          {record.strategyType === 'TARGET' && (
            <Button
              type="link"
              onClick={() => { setDetailStrategy(record); setDetailVisible(true); }}
            >
              {t('text.strategy.targetAction')}
            </Button>
          )}
          <Button
            type="link"
            icon={<ExperimentOutlined />}
            onClick={() => {
              if (record.strategyType === 'TARGET') {
                // TARGET 策略走 /admin/backtest/target，不走 /admin/backtest/run
                setTargetBacktestStrategy(record);
                setTargetBacktestVisible(true);
              } else {
                setBacktestStrategy(record);
                setBacktestVisible(true);
              }
            }}
          >
            {t('text.strategy.backtest')}
          </Button>
          <Popconfirm
            title={t('message.strategy.deleteConfirm')}
            onConfirm={() => handleDelete(record.id)}
          >
            <Button type="link" danger icon={<DeleteOutlined />}>
              {t('common.delete')}
            </Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  return (
    <div>
      <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <h2 style={{ margin: 0, fontSize: 20, fontWeight: 600 }}>{t('text.strategy.configTitle')}</h2>
        <Space>
          <Button icon={<ReloadOutlined />} onClick={loadData}>
            {t('text.quote.refresh')}
          </Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>
            {t('common.add')}
          </Button>
        </Space>
      </div>

      <Table
        columns={columns}
        dataSource={strategies}
        loading={loading}
        rowKey="id"
        scroll={{ x: 'max-content' }}
        pagination={{
          current: pageNum,
          pageSize,
          total,
          showTotal: (t) => `共 ${t} 条`,
          onChange: (p, s) => { setPageNum(p); setPageSize(s); },
        }}
      />

      {/* 创建/编辑策略弹窗 */}
      <Modal
        title={editingId ? t('common.edit') + ' ' + t('text.strategy.name') : t('common.add') + ' ' + t('text.strategy.name')}
        open={modalVisible}
        onOk={handleSubmit}
        confirmLoading={modalLoading}
        onCancel={() => { setModalVisible(false); setEditingRecord(null); }}
        width={720}
      >
        <Form form={form} layout="vertical">
          <Form.Item
            name="name"
            label={t('text.strategy.name')}
            rules={[{ required: true, message: t('placeholder.strategy.name') }]}
          >
            <Input placeholder={t('placeholder.strategy.name')} />
          </Form.Item>

          <Form.Item name="description" label={t('text.strategy.description')}>
            <Input.TextArea placeholder={t('placeholder.strategy.description')} rows={2} />
          </Form.Item>

          <Form.Item name="strategyType" label={t('text.strategy.strategyType')} initialValue="SIGNAL">
            <Select
              style={{ width: 240 }}
              options={[
                { value: 'SIGNAL', label: t('text.strategy.strategyTypeSignal') },
                { value: 'TARGET', label: t('text.strategy.strategyTypeTarget') },
              ]}
              onChange={(val: StrategyType) => handleStrategyTypeChange(val)}
            />
          </Form.Item>

          {formStrategyType === 'TARGET' ? (
            <>
              <Space style={{ width: '100%' }} size="large" wrap>
                <Form.Item
                  name="exchange"
                  label={t('text.strategy.exchange')}
                  rules={[{ required: true, message: t('placeholder.strategy.exchange') }]}
                >
                  <Select
                    placeholder={t('placeholder.strategy.exchange')}
                    style={{ width: 160 }}
                    onChange={(val: string) => {
                      form.setFieldValue('symbol', undefined);
                      fetchSymbolsByExchange(val);
                    }}
                  >
                    <Select.Option value="binance">Binance</Select.Option>
                    <Select.Option value="okx">OKX</Select.Option>
                  </Select>
                </Form.Item>
                <Form.Item
                  name="symbol"
                  label={t('text.strategy.symbol')}
                  rules={[{ required: true, message: t('placeholder.strategy.symbol') }]}
                >
                  <Select
                    showSearch
                    placeholder={t('placeholder.strategy.symbol')}
                    style={{ width: 160 }}
                    loading={symbolsLoading}
                    options={symbolOptions}
                    filterOption={(input, option) =>
                      ((option?.value as string) ?? '').toLowerCase().includes(input.toLowerCase())
                    }
                  />
                </Form.Item>
                <Form.Item label={t('text.strategy.interval')}>
                  <Input value="4h" disabled style={{ width: 100 }} />
                </Form.Item>
                <Form.Item
                  name="executionMode"
                  label={t('text.trading.executionMode')}
                  rules={[{ required: true, message: t('placeholder.common.select') }]}
                  initialValue="PAPER"
                >
                  <Select style={{ width: 160 }}>
                    <Select.Option value="PAPER">{t('text.trading.executionPaper')}</Select.Option>
                    {targetLiveEnabled && <Select.Option value="LIVE">{t('text.trading.executionLive')}</Select.Option>}
                  </Select>
                </Form.Item>
                {targetLiveEnabled && (
                  <Form.Item label={t('text.strategy.capitalBase')}>
                    <Input value={t('text.strategy.totalEquity')} disabled style={{ width: 140 }} />
                  </Form.Item>
                )}
              </Space>
              <Space style={{ width: '100%' }} size="large" wrap>
                <Form.Item
                  name="accountId"
                  label={t('text.trading.account')}
                  rules={[{ required: true, message: t('placeholder.common.select') }]}
                >
                  <Select
                    showSearch
                    optionFilterProp="label"
                    placeholder={t('placeholder.common.select')}
                    style={{ width: 280 }}
                    options={futuresAccounts.map((acc) => ({
                      value: acc.id,
                      label: `${acc.name} (${acc.exchange}${acc.marketType ? ` · ${acc.marketType}` : ''})`,
                    }))}
                    onChange={(val: string) => {
                      const acct = accounts.find((a) => a.id === val);
                      setSelectedAccountMarketType(acct?.marketType || null);
                    }}
                  />
                </Form.Item>
                <Form.Item
                  name="initialCapital"
                  label={t('text.trading.initialCapital')}
                  rules={[{ required: true, message: t('placeholder.common.select') }]}
                >
                  <InputNumber min={1} step={100} style={{ width: 150 }} addonAfter="USDT" />
                </Form.Item>
                <Form.Item
                  name="positionRatio"
                  label={t('text.trading.positionRatio')}
                  tooltip={t('text.trading.positionRatioTip')}
                  rules={[{ required: true, message: t('placeholder.common.select') }]}
                >
                  <InputNumber min={0.01} max={1} step={0.01} style={{ width: 120 }} />
                </Form.Item>
                <Form.Item
                  name="leverage"
                  label={t('text.trading.leverage')}
                  rules={[{ required: true, message: t('placeholder.common.select') }]}
                >
                  <InputNumber min={1} max={125} step={1} style={{ width: 120 }} addonAfter="x" />
                </Form.Item>
                <Form.Item
                  name="marginType"
                  label={t('text.trading.marginType')}
                  rules={[{ required: true, message: t('placeholder.common.select') }]}
                >
                  <Select style={{ width: 120 }}>
                    <Select.Option value="ISOLATED">{t('text.trading.isolated')}</Select.Option>
                    <Select.Option value="CROSS">{t('text.trading.cross')}</Select.Option>
                  </Select>
                </Form.Item>
              </Space>
              <Space style={{ width: '100%' }} size="large" wrap>
                <Form.Item
                  name="feeRate"
                  label={t('text.strategy.feeRate')}
                >
                  <InputNumber min={0} max={1} step={0.0001} style={{ width: 160 }} placeholder="0.0005" />
                </Form.Item>
                <Form.Item
                  name="stopLossPct"
                  label={t('text.strategy.stopLossPctLabel')}
                  tooltip={t('text.strategy.stopLossPctTip')}
                  extra={<div style={{ maxWidth: 220 }}>{t('text.strategy.stopLossApplyHint')}</div>}
                >
                  <InputNumber min={0} max={50} step={0.5} style={{ width: 150 }} addonAfter="%" placeholder={t('text.trading.disabled')} />
                </Form.Item>
                <Form.Item
                  name="autoTrade"
                  label={t('text.trading.autoTrade')}
                  valuePropName="checked"
                  getValueFromEvent={(checked: boolean) => (checked ? 1 : 0)}
                  getValueProps={(value: number) => ({ checked: value === 1 })}
                >
                  <Switch
                    checkedChildren={t('common.enabled')}
                    unCheckedChildren={t('common.disabled')}
                    onChange={(checked) => setAutoTradeEnabled(checked)}
                  />
                </Form.Item>
              </Space>
            </>
          ) : (
            <>
          <Space style={{ width: '100%' }} size="large">
            <Form.Item
              name="exchange"
              label={t('text.strategy.exchange')}
              rules={[{ required: true, message: t('placeholder.strategy.exchange') }]}
            >
              <Select
                placeholder={t('placeholder.strategy.exchange')}
                style={{ width: 200 }}
                onChange={(val: string) => {
                  form.setFieldValue('symbol', undefined);
                  fetchSymbolsByExchange(val);
                }}
              >
                <Select.Option value="binance">Binance</Select.Option>
                <Select.Option value="okx">OKX</Select.Option>
              </Select>
            </Form.Item>

            <Form.Item
              name="symbol"
              label={t('text.strategy.symbol')}
              rules={[{ required: true, message: t('placeholder.strategy.symbol') }]}
            >
              <Select
                showSearch
                placeholder={t('placeholder.strategy.symbol')}
                style={{ width: 200 }}
                loading={symbolsLoading}
                options={symbolOptions}
                filterOption={(input, option) =>
                  (option?.value as string ?? '').toLowerCase().includes(input.toLowerCase())
                }
              />
            </Form.Item>

            <Form.Item
              name="interval"
              label={t('text.strategy.interval')}
              rules={[{ required: true, message: t('placeholder.strategy.interval') }]}
            >
              <Select placeholder={t('placeholder.strategy.interval')} style={{ width: 120 }} options={INTERVAL_OPTIONS} />
            </Form.Item>
          </Space>

          <Divider>{t('text.strategy.indicators')}</Divider>

          <Form.List name="indicatorConfigs">
            {(fields, { add, remove }) => (
              <>
                {fields.map((field, index) => (
                  <Card
                    key={field.key}
                    size="small"
                    style={{ marginBottom: 12 }}
                    extra={
                      <Space>
                        <Tooltip title={t('text.strategy.hardFilterTip')}>
                          <Space size={4}>
                            <span style={{ fontSize: 12, color: hardFilters[index] ? '#fa8c16' : undefined }}>
                              {t('text.strategy.hardFilter')}
                            </span>
                            <Form.Item name={[field.name, 'hardFilter']} valuePropName="checked" noStyle>
                              <Switch
                                size="small"
                                onChange={(checked) => {
                                  setHardFilters((prev) => {
                                    const next = [...prev];
                                    next[index] = checked;
                                    return next;
                                  });
                                }}
                              />
                            </Form.Item>
                          </Space>
                        </Tooltip>
                        {fields.length > 1 && (
                          <Button
                            type="link"
                            danger
                            size="small"
                            onClick={() => {
                              remove(field.name);
                              setIndicatorTypes((prev) => prev.filter((_, i) => i !== index));
                              setHardFilters((prev) => prev.filter((_, i) => i !== index));
                            }}
                          >
                            {t('common.delete')}
                          </Button>
                        )}
                      </Space>
                    }
                  >
                    <Space align="start" wrap>
                      <Form.Item
                        name={[field.name, 'indicatorType']}
                        label={t('text.strategy.indicatorType')}
                        rules={[{ required: true, message: t('placeholder.common.select') }]}
                      >
                        <Select
                          placeholder={t('placeholder.common.select')}
                          style={{ width: 220 }}
                          options={INDICATOR_OPTIONS}
                          onChange={(val: IndicatorType) => {
                            setIndicatorTypes((prev) => {
                              const next = [...prev];
                              next[index] = val;
                              return next;
                            });
                          }}
                        />
                      </Form.Item>

                      {!hardFilters[index] && (
                        <>
                          <Form.Item
                            name={[field.name, 'weight']}
                            label={t('text.strategy.weight')}
                            initialValue={50}
                            rules={[{ required: true }]}
                          >
                            <InputNumber min={1} max={100} style={{ width: 80 }} />
                          </Form.Item>

                          <Form.Item
                            name={[field.name, 'penaltyWeight']}
                            label={t('text.strategy.penaltyWeight')}
                            initialValue={0}
                            tooltip={t('text.strategy.penaltyWeightTip')}
                          >
                            <InputNumber min={0} max={100} style={{ width: 80 }} />
                          </Form.Item>
                        </>
                      )}

                      <Form.Item
                        name={[field.name, 'interval']}
                        label={t('text.strategy.indicatorInterval')}
                      >
                        <Select
                          allowClear
                          placeholder={t('text.strategy.useDefault')}
                          style={{ width: 120 }}
                          options={INTERVAL_OPTIONS}
                        />
                      </Form.Item>

                      <IndicatorParamsFields type={indicatorTypes[index]} prefix={[field.name]} />
                    </Space>

                    {/* 数值条件区域：仅在硬性过滤模式下显示 */}
                    {hardFilters[index] && (
                      <div style={{ marginTop: 8 }}>
                        <Divider plain style={{ margin: '6px 0', fontSize: 12 }}>
                          {t('text.strategy.filterConditions')}
                          <span style={{ color: '#999', marginLeft: 8, fontWeight: 'normal' }}>
                            {t('text.strategy.filterConditionsTip')}
                          </span>
                        </Divider>
                        <Form.List name={[field.name, 'filterConditions']}>
                          {(condFields, { add: addCond, remove: removeCond }) => (
                            <>
                              {condFields.map((condField) => (
                                <Space key={condField.key} style={{ marginBottom: 6, display: 'flex' }} align="center">
                                  <Form.Item name={[condField.name, 'field']} noStyle>
                                    <AutoComplete
                                      style={{ width: 150 }}
                                      placeholder={t('placeholder.strategy.filterField')}
                                      options={getIndicatorValueFields(
                                        indicatorTypes[index] as IndicatorType,
                                        form.getFieldValue(['indicatorConfigs', field.name, 'params']),
                                      ).map((f) => ({ value: f }))}
                                      filterOption={(input, opt) =>
                                        (opt?.value ?? '').toLowerCase().includes(input.toLowerCase())
                                      }
                                    />
                                  </Form.Item>
                                  <Form.Item name={[condField.name, 'op']} noStyle initialValue="GT">
                                    <Select style={{ width: 70 }} options={FILTER_OP_OPTIONS} />
                                  </Form.Item>
                                  <Form.Item name={[condField.name, 'threshold']} noStyle>
                                    <InputNumber style={{ width: 100 }} placeholder="0" step={0.1} />
                                  </Form.Item>
                                  <Form.Item name={[condField.name, 'applyTo']} noStyle>
                                    <Select
                                      style={{ width: 90 }}
                                      placeholder={t('text.strategy.filterApplyToBoth')}
                                      allowClear
                                      options={FILTER_APPLY_TO_OPTIONS}
                                    />
                                  </Form.Item>
                                  <Button
                                    type="link"
                                    danger
                                    size="small"
                                    onClick={() => removeCond(condField.name)}
                                  >
                                    {t('common.delete')}
                                  </Button>
                                </Space>
                              ))}
                              {condFields.length === 0 && (
                                <div style={{ color: '#999', fontSize: 12, marginBottom: 6 }}>
                                  {t('text.strategy.filterConditionsEmpty')}
                                </div>
                              )}
                              <Button
                                size="small"
                                type="dashed"
                                onClick={() => addCond({ op: 'GT' })}
                                icon={<PlusOutlined />}
                              >
                                {t('text.strategy.addCondition')}
                              </Button>
                            </>
                          )}
                        </Form.List>
                      </div>
                    )}

                    {/* 投票条件：非硬性过滤器时显示 buyConditions / sellConditions */}
                    {!hardFilters[index] && (
                      <div style={{ marginTop: 8 }}>
                        <Divider plain style={{ margin: '6px 0', fontSize: 12 }}>
                          {t('text.strategy.votingConditions')}
                          <span style={{ color: '#999', marginLeft: 8, fontWeight: 'normal' }}>
                            {t('text.strategy.votingConditionsTip')}
                          </span>
                        </Divider>
                        <div style={{ marginBottom: 10 }}>
                          <span style={{ fontSize: 12, color: '#52c41a', marginBottom: 4, display: 'block' }}>
                            ▲ {t('text.strategy.buyConditions')}
                          </span>
                          <VotingConditionsList
                            listName={[field.name, 'buyConditions']}
                            conditionType="buy"
                            fieldOptions={getIndicatorValueFields(
                              indicatorTypes[index] as IndicatorType,
                              form.getFieldValue(['indicatorConfigs', field.name, 'params']),
                            )}
                          />
                        </div>
                        <div>
                          <span style={{ fontSize: 12, color: '#ff4d4f', marginBottom: 4, display: 'block' }}>
                            ▼ {t('text.strategy.sellConditions')}
                          </span>
                          <VotingConditionsList
                            listName={[field.name, 'sellConditions']}
                            conditionType="sell"
                            fieldOptions={getIndicatorValueFields(
                              indicatorTypes[index] as IndicatorType,
                              form.getFieldValue(['indicatorConfigs', field.name, 'params']),
                            )}
                          />
                        </div>
                      </div>
                    )}
                  </Card>
                ))}

                <Button
                  type="dashed"
                  onClick={() => {
                    add({});
                    setIndicatorTypes((prev) => [...prev, undefined]);
                    setHardFilters((prev) => [...prev, false]);
                  }}
                  block
                  icon={<PlusOutlined />}
                >
                  {t('text.strategy.addIndicator')}
                </Button>
              </>
            )}
          </Form.List>

          <Divider>{t('text.strategy.exitIndicators')}</Divider>

          <Form.List name="exitIndicatorConfigs">
            {(fields, { add, remove }) => (
              <>
                {fields.map((field, index) => (
                  <Card
                    key={field.key}
                    size="small"
                    style={{ marginBottom: 12 }}
                    extra={
                      <Space>
                        <Tooltip title={t('text.strategy.hardFilterTip')}>
                          <Space size={4}>
                            <span style={{ fontSize: 12, color: exitHardFilters[index] ? '#fa8c16' : undefined }}>
                              {t('text.strategy.hardFilter')}
                            </span>
                            <Form.Item name={[field.name, 'hardFilter']} valuePropName="checked" noStyle>
                              <Switch
                                size="small"
                                onChange={(checked) => {
                                  setExitHardFilters((prev) => {
                                    const next = [...prev];
                                    next[index] = checked;
                                    return next;
                                  });
                                }}
                              />
                            </Form.Item>
                          </Space>
                        </Tooltip>
                        <Button
                          type="link"
                          danger
                          size="small"
                          onClick={() => {
                            remove(field.name);
                            setExitIndicatorTypes((prev) => prev.filter((_, i) => i !== index));
                            setExitHardFilters((prev) => prev.filter((_, i) => i !== index));
                          }}
                        >
                          {t('common.delete')}
                        </Button>
                      </Space>
                    }
                  >
                    <Space align="start" wrap>
                      <Form.Item
                        name={[field.name, 'indicatorType']}
                        label={t('text.strategy.indicatorType')}
                        rules={[{ required: true, message: t('placeholder.common.select') }]}
                      >
                        <Select
                          placeholder={t('placeholder.common.select')}
                          style={{ width: 220 }}
                          options={INDICATOR_OPTIONS}
                          onChange={(val: IndicatorType) => {
                            setExitIndicatorTypes((prev) => {
                              const next = [...prev];
                              next[index] = val;
                              return next;
                            });
                          }}
                        />
                      </Form.Item>

                      {!exitHardFilters[index] && (
                        <>
                          <Form.Item
                            name={[field.name, 'weight']}
                            label={t('text.strategy.weight')}
                            initialValue={50}
                            rules={[{ required: true }]}
                          >
                            <InputNumber min={1} max={100} style={{ width: 80 }} />
                          </Form.Item>

                          <Form.Item
                            name={[field.name, 'penaltyWeight']}
                            label={t('text.strategy.penaltyWeight')}
                            initialValue={0}
                            tooltip={t('text.strategy.penaltyWeightTip')}
                          >
                            <InputNumber min={0} max={100} style={{ width: 80 }} />
                          </Form.Item>
                        </>
                      )}

                      <Form.Item
                        name={[field.name, 'interval']}
                        label={t('text.strategy.indicatorInterval')}
                      >
                        <Select
                          allowClear
                          placeholder={t('text.strategy.useDefault')}
                          style={{ width: 120 }}
                          options={INTERVAL_OPTIONS}
                        />
                      </Form.Item>

                      <IndicatorParamsFields type={exitIndicatorTypes[index]} prefix={[field.name]} />
                    </Space>

                    {/* 数值条件区域：仅在硬性过滤模式下显示 */}
                    {exitHardFilters[index] && (
                      <div style={{ marginTop: 8 }}>
                        <Divider plain style={{ margin: '6px 0', fontSize: 12 }}>
                          {t('text.strategy.filterConditions')}
                          <span style={{ color: '#999', marginLeft: 8, fontWeight: 'normal' }}>
                            {t('text.strategy.filterConditionsTip')}
                          </span>
                        </Divider>
                        <Form.List name={[field.name, 'filterConditions']}>
                          {(condFields, { add: addCond, remove: removeCond }) => (
                            <>
                              {condFields.map((condField) => (
                                <Space key={condField.key} style={{ marginBottom: 6, display: 'flex' }} align="center">
                                  <Form.Item name={[condField.name, 'field']} noStyle>
                                    <AutoComplete
                                      style={{ width: 150 }}
                                      placeholder={t('placeholder.strategy.filterField')}
                                      options={getIndicatorValueFields(
                                        exitIndicatorTypes[index] as IndicatorType,
                                        form.getFieldValue(['exitIndicatorConfigs', field.name, 'params']),
                                      ).map((f) => ({ value: f }))}
                                      filterOption={(input, opt) =>
                                        (opt?.value ?? '').toLowerCase().includes(input.toLowerCase())
                                      }
                                    />
                                  </Form.Item>
                                  <Form.Item name={[condField.name, 'op']} noStyle initialValue="GT">
                                    <Select style={{ width: 70 }} options={FILTER_OP_OPTIONS} />
                                  </Form.Item>
                                  <Form.Item name={[condField.name, 'threshold']} noStyle>
                                    <InputNumber style={{ width: 100 }} placeholder="0" step={0.1} />
                                  </Form.Item>
                                  <Form.Item name={[condField.name, 'applyTo']} noStyle>
                                    <Select
                                      style={{ width: 90 }}
                                      placeholder={t('text.strategy.filterApplyToBoth')}
                                      allowClear
                                      options={FILTER_APPLY_TO_OPTIONS}
                                    />
                                  </Form.Item>
                                  <Button
                                    type="link"
                                    danger
                                    size="small"
                                    onClick={() => removeCond(condField.name)}
                                  >
                                    {t('common.delete')}
                                  </Button>
                                </Space>
                              ))}
                              {condFields.length === 0 && (
                                <div style={{ color: '#999', fontSize: 12, marginBottom: 6 }}>
                                  {t('text.strategy.filterConditionsEmpty')}
                                </div>
                              )}
                              <Button
                                size="small"
                                type="dashed"
                                onClick={() => addCond({ op: 'GT' })}
                                icon={<PlusOutlined />}
                              >
                                {t('text.strategy.addCondition')}
                              </Button>
                            </>
                          )}
                        </Form.List>
                      </div>
                    )}

                    {/* 投票条件：非硬性过滤器时显示 buyConditions / sellConditions */}
                    {!exitHardFilters[index] && (
                      <div style={{ marginTop: 8 }}>
                        <Divider plain style={{ margin: '6px 0', fontSize: 12 }}>
                          {t('text.strategy.votingConditions')}
                          <span style={{ color: '#999', marginLeft: 8, fontWeight: 'normal' }}>
                            {t('text.strategy.votingConditionsTip')}
                          </span>
                        </Divider>
                        <div style={{ marginBottom: 10 }}>
                          <span style={{ fontSize: 12, color: '#52c41a', marginBottom: 4, display: 'block' }}>
                            ▲ {t('text.strategy.buyConditions')}
                          </span>
                          <VotingConditionsList
                            listName={[field.name, 'buyConditions']}
                            conditionType="buy"
                            fieldOptions={getIndicatorValueFields(
                              exitIndicatorTypes[index] as IndicatorType,
                              form.getFieldValue(['exitIndicatorConfigs', field.name, 'params']),
                            )}
                          />
                        </div>
                        <div>
                          <span style={{ fontSize: 12, color: '#ff4d4f', marginBottom: 4, display: 'block' }}>
                            ▼ {t('text.strategy.sellConditions')}
                          </span>
                          <VotingConditionsList
                            listName={[field.name, 'sellConditions']}
                            conditionType="sell"
                            fieldOptions={getIndicatorValueFields(
                              exitIndicatorTypes[index] as IndicatorType,
                              form.getFieldValue(['exitIndicatorConfigs', field.name, 'params']),
                            )}
                          />
                        </div>
                      </div>
                    )}
                  </Card>
                ))}

                <Button
                  type="dashed"
                  onClick={() => {
                    add({});
                    setExitIndicatorTypes((prev) => [...prev, undefined]);
                    setExitHardFilters((prev) => [...prev, false]);
                  }}
                  block
                  icon={<PlusOutlined />}
                >
                  {t('text.strategy.addExitIndicator')}
                </Button>
              </>
            )}
          </Form.List>

          <Divider>{t('text.trading.title')}</Divider>

          <Form.Item
            name="autoTrade"
            label={t('text.trading.autoTrade')}
            valuePropName="checked"
            getValueFromEvent={(checked: boolean) => checked ? 1 : 0}
            getValueProps={(value: number) => ({ checked: value === 1 })}
          >
            <Switch
              checkedChildren={t('common.enabled')}
              unCheckedChildren={t('common.disabled')}
              onChange={(checked) => setAutoTradeEnabled(checked)}
            />
          </Form.Item>

          <Form.Item
            name="minSignalStrength"
            label={t('text.trading.minSignalStrength')}
            initialValue={60}
            tooltip={t('text.trading.minSignalStrengthTip')}
          >
            <InputNumber
              min={0}
              max={100}
              style={{ width: 120 }}
              addonAfter="%"
            />
          </Form.Item>

          {autoTradeEnabled && (
            <>
              <Space style={{ width: '100%' }} size="large" wrap>
                <Form.Item
                  name="tradeMode"
                  label={t('text.trading.tradeMode')}
                  rules={[{ required: true, message: t('placeholder.common.select') }]}
                  initialValue="AUTO"
                >
                  <Select style={{ width: 160 }}>
                    <Select.Option value="AUTO">{t('text.trading.tradeModeAuto')}</Select.Option>
                    <Select.Option value="MANUAL">{t('text.trading.tradeModeManual')}</Select.Option>
                  </Select>
                </Form.Item>

                <Form.Item
                  name="executionMode"
                  label={t('text.trading.executionMode')}
                  rules={[{ required: true, message: t('placeholder.common.select') }]}
                  initialValue="PAPER"
                >
                  <Select style={{ width: 160 }}>
                    <Select.Option value="PAPER">{t('text.trading.executionPaper')}</Select.Option>
                    <Select.Option value="LIVE">{t('text.trading.executionLive')}</Select.Option>
                  </Select>
                </Form.Item>

                <Form.Item
                  name="accountId"
                  label={t('text.trading.account')}
                >
                  <Select
                    style={{ width: 200 }}
                    allowClear
                    placeholder={t('placeholder.common.select')}
                    onChange={(val: string) => {
                      const acct = accounts.find((a) => a.id === val);
                      setSelectedAccountMarketType(acct?.marketType || null);
                    }}
                  >
                    {accounts.map((acc) => (
                      <Select.Option key={acc.id} value={acc.id}>
                        {acc.name} ({acc.exchange}
                        {acc.marketType && acc.marketType !== 'SPOT' ? ` · ${acc.marketType}` : ''})
                      </Select.Option>
                    ))}
                  </Select>
                </Form.Item>

                {/* 合约参数（仅合约账户显示）*/}
                {selectedAccountMarketType && selectedAccountMarketType !== 'SPOT' && (
                  <>
                    <Form.Item name="leverage" label="杠杆倍数" initialValue={1}>
                      <InputNumber min={1} max={125} step={1} style={{ width: 120 }} addonAfter="x" />
                    </Form.Item>
                    <Form.Item name="marginType" label="保证金模式" initialValue="ISOLATED">
                      <Select style={{ width: 120 }}>
                        <Select.Option value="ISOLATED">逐仓</Select.Option>
                        <Select.Option value="CROSS">全仓</Select.Option>
                      </Select>
                    </Form.Item>
                  </>
                )}
              </Space>

              <Space style={{ width: '100%' }} size="large" wrap>
                <Form.Item
                  name="positionSizing"
                  label={t('text.trading.positionSizing')}
                  initialValue="FIXED"
                >
                  <Select style={{ width: 160 }} onChange={(val) => setPositionSizingMode(val)}>
                    <Select.Option value="FIXED">{t('text.trading.positionSizingFixed')}</Select.Option>
                    <Select.Option value="PERCENT">{t('text.trading.positionSizingPercent')}</Select.Option>
                  </Select>
                </Form.Item>

                {positionSizingMode === 'FIXED' ? (
                  <Form.Item
                    name="tradeQuantity"
                    label={t('text.trading.tradeQuantity')}
                    rules={[{ required: positionSizingMode === 'FIXED', message: t('text.trading.tradeQuantityPlaceholder') }]}
                  >
                    <InputNumber min={0} step={0.001} style={{ width: 160 }} placeholder="0.001" />
                  </Form.Item>
                ) : (
                  <>
                    <Form.Item
                      name="positionRatio"
                      label={t('text.trading.positionRatio')}
                      tooltip={t('text.trading.positionRatioTip')}
                      initialValue={1.0}
                    >
                      <InputNumber min={0.01} max={1} step={0.1} style={{ width: 160 }} addonAfter="x" />
                    </Form.Item>
                    {executionMode === 'LIVE' && (
                      <Form.Item
                        name="capitalBase"
                        label={t('text.strategy.capitalBase')}
                        initialValue="AVAILABLE"
                        tooltip={t('text.strategy.capitalBaseTip')}
                      >
                        <Select style={{ width: 160 }}>
                          <Select.Option value="AVAILABLE">{t('text.strategy.availableBalance')}</Select.Option>
                          <Select.Option value="EQUITY">{t('text.strategy.totalEquity')}</Select.Option>
                        </Select>
                      </Form.Item>
                    )}
                    <Form.Item
                      name="initialCapital"
                      label={t('text.trading.initialCapital')}
                      tooltip={t('text.trading.initialCapitalTip')}
                      initialValue={10000}
                    >
                      <InputNumber min={0} step={100} style={{ width: 160 }} addonAfter="USDT" />
                    </Form.Item>
                  </>
                )}
              </Space>

              <Space style={{ width: '100%' }} size="large" wrap>
                <Form.Item
                  name="stopLossPct"
                  label={t('text.trading.stopLoss')}
                  tooltip={t('text.trading.stopLossTip')}
                  extra={<div style={{ maxWidth: 220 }}>{t('text.strategy.stopLossApplyHint')}</div>}
                >
                  <InputNumber min={0} max={100} step={0.5} style={{ width: 140 }} addonAfter="%" />
                </Form.Item>

                <Form.Item
                  name="atrStopMultiplier"
                  label={t('text.trading.atrStopMultiplier')}
                  tooltip={t('text.trading.atrStopMultiplierTip')}
                >
                  <InputNumber min={0.1} max={20} step={0.1} style={{ width: 140 }} addonAfter="× ATR" placeholder="2.0" />
                </Form.Item>

                <Form.Item
                  name="takeProfitPct"
                  label={t('text.trading.takeProfit')}
                  tooltip={t('text.trading.takeProfitTip')}
                >
                  <InputNumber min={0} max={1000} step={0.5} style={{ width: 140 }} addonAfter="%" />
                </Form.Item>

                <Form.Item
                  name="atrTakeProfitMultiplier"
                  label={t('text.trading.atrTakeProfitMultiplier')}
                  tooltip={t('text.trading.atrTakeProfitMultiplierTip')}
                >
                  <InputNumber min={0.1} max={50} step={0.1} style={{ width: 140 }} addonAfter="× ATR" placeholder="3.0" />
                </Form.Item>

                <Form.Item
                  name="feeRate"
                  label={t('text.trading.feeRate')}
                  tooltip={t('text.trading.feeRateTip')}
                >
                  <InputNumber min={0} max={0.1} step={0.0001} style={{ width: 160 }} placeholder="0.001" />
                </Form.Item>

                <Form.Item
                  name="maxHoldingBars"
                  label={t('text.trading.maxHoldingBars')}
                  tooltip={t('text.trading.maxHoldingBarsTip')}
                >
                  <InputNumber min={1} step={1} style={{ width: 140 }} placeholder={t('text.trading.unlimited')} />
                </Form.Item>

                <Form.Item
                  name="trailingDropPct"
                  label={t('text.trading.trailingDropPct')}
                  tooltip={t('text.trading.trailingDropPctTip')}
                >
                  <InputNumber min={0.1} max={100} step={0.1} style={{ width: 140 }} addonAfter="%" placeholder="5.0" />
                </Form.Item>

                <Form.Item
                  name="superTrendSlOffsetPct"
                  label={t('text.trading.superTrendSlOffsetPct')}
                  tooltip={t('text.trading.superTrendSlOffsetPctTip')}
                >
                  <InputNumber min={0} max={20} step={0.1} style={{ width: 140 }} addonAfter="%" placeholder="1.0" />
                </Form.Item>

                <Form.Item
                  name="exitOnOppositeVoteRatio"
                  label={t('text.trading.exitOnOppositeVoteRatio')}
                  tooltip={t('text.trading.exitOnOppositeVoteRatioTip')}
                >
                  <InputNumber min={0.05} max={1} step={0.05} style={{ width: 140 }} placeholder={t('text.trading.disabled')} />
                </Form.Item>

                <Form.Item
                  name="pauseOnStopLoss"
                  label={t('text.trading.pauseOnStopLoss')}
                  tooltip={t('text.trading.pauseOnStopLossTip')}
                  valuePropName="checked"
                >
                  <Switch />
                </Form.Item>

                {/* EMA_TRAIL 动态止损（4 参数）—— emaTrailPeriod 非空即启用 */}
                <Form.Item
                  name="emaTrailPeriod"
                  label={t('text.trading.emaTrailPeriod')}
                  tooltip={t('text.trading.emaTrailPeriodTip')}
                >
                  <InputNumber min={5} max={200} step={1} style={{ width: 140 }} placeholder="21" />
                </Form.Item>

                <Form.Item
                  name="emaTrailLookback"
                  label={t('text.trading.emaTrailLookback')}
                  tooltip={t('text.trading.emaTrailLookbackTip')}
                >
                  <InputNumber min={1} max={200} step={1} style={{ width: 140 }} placeholder="20" />
                </Form.Item>

                <Form.Item
                  name="emaTrailBufferPct"
                  label={t('text.trading.emaTrailBufferPct')}
                  tooltip={t('text.trading.emaTrailBufferPctTip')}
                >
                  <InputNumber min={0.05} max={5} step={0.05} style={{ width: 140 }} addonAfter="%" placeholder="0.5" />
                </Form.Item>

                <Form.Item
                  name="emaTrailingEnabled"
                  label={t('text.trading.emaTrailingEnabled')}
                  tooltip={t('text.trading.emaTrailingEnabledTip')}
                  valuePropName="checked"
                  getValueFromEvent={(checked) => (checked ? 1 : 0)}
                  getValueProps={(v) => ({ checked: v === 1 || v === undefined || v === null })}
                >
                  <Switch />
                </Form.Item>
              </Space>

              <TpMakerFields form={form} accounts={accounts} status={tpMakerStatus} />

              <Divider titlePlacement="left" style={{ marginTop: 8 }}>
                {t('text.trading.stagedTakeProfit')}
                <Tooltip title={t('text.trading.stagedTpEnableTip')}>
                  <span style={{ marginLeft: 8, color: '#999', fontSize: 12, cursor: 'help' }}>?</span>
                </Tooltip>
              </Divider>
              <Form.Item shouldUpdate noStyle>
                {({ getFieldValue }) => {
                  const s1 = Number(getFieldValue('takeProfitSize1') || 0);
                  const s2 = Number(getFieldValue('takeProfitSize2') || 0);
                  const s3 = Number(getFieldValue('takeProfitSize3') || 0);
                  const sum = s1 + s2 + s3;
                  const maxStage = s3 > 0 ? 3 : (s2 > 0 ? 2 : (s1 > 0 ? 1 : 0));
                  let hint: ReactNode = null;
                  if (s1 > 0) {
                    if (sum > 100) {
                      hint = <span style={{ color: '#ff4d4f' }}>{t('text.trading.stagedTpSumExceed')}</span>;
                    } else if (sum >= 100) {
                      hint = <span style={{ color: '#52c41a' }}>{t('text.trading.stagedTpSumFull')}</span>;
                    } else {
                      hint = <span style={{ color: '#999' }}>{t('text.trading.stagedTpSumLine', { sum, remain: (100 - sum).toFixed(2) })}</span>;
                    }
                  }
                  return (
                    <>
                      <Space size="large" wrap>
                        <Form.Item
                          name="takeProfitPct1"
                          label={`${t('text.trading.stagedTpStage', { n: 1 })} · ${t('text.trading.stagedTpPct')}`}
                          tooltip={t('text.trading.stagedTpPctTip')}
                        >
                          <InputNumber min={0} max={1000} step={0.5} style={{ width: 150 }} addonAfter="%" />
                        </Form.Item>
                        <Form.Item
                          name="takeProfitSize1"
                          label={`${t('text.trading.stagedTpStage', { n: 1 })} · ${t('text.trading.stagedTpSize')}`}
                          tooltip={t('text.trading.stagedTpSizeTip')}
                        >
                          <InputNumber min={0} max={100} step={5} style={{ width: 150 }} addonAfter="%" />
                        </Form.Item>
                        <Form.Item
                          name="takeProfitPct2"
                          label={`${t('text.trading.stagedTpStage', { n: 2 })} · ${t('text.trading.stagedTpPct')}`}
                        >
                          <InputNumber min={0} max={1000} step={0.5} style={{ width: 150 }} addonAfter="%" />
                        </Form.Item>
                        <Form.Item
                          name="takeProfitSize2"
                          label={`${t('text.trading.stagedTpStage', { n: 2 })} · ${t('text.trading.stagedTpSize')}`}
                        >
                          <InputNumber min={0} max={100} step={5} style={{ width: 150 }} addonAfter="%" />
                        </Form.Item>
                        <Form.Item
                          name="takeProfitPct3"
                          label={`${t('text.trading.stagedTpStage', { n: 3 })} · ${t('text.trading.stagedTpPct')}`}
                        >
                          <InputNumber min={0} max={1000} step={0.5} style={{ width: 150 }} addonAfter="%" />
                        </Form.Item>
                        <Form.Item
                          name="takeProfitSize3"
                          label={`${t('text.trading.stagedTpStage', { n: 3 })} · ${t('text.trading.stagedTpSize')}`}
                        >
                          <InputNumber min={0} max={100} step={5} style={{ width: 150 }} addonAfter="%" />
                        </Form.Item>
                        <Form.Item
                          name="moveStopToBreakevenAfterStage"
                          label={t('text.trading.moveStopToBreakeven')}
                          tooltip={t('text.trading.moveStopToBreakevenTip')}
                          initialValue={0}
                        >
                          <Select style={{ width: 180 }}
                            options={[
                              { value: 0, label: t('text.trading.moveStopToBreakevenNone') },
                              ...(maxStage >= 1 ? [{ value: 1, label: t('text.trading.moveStopToBreakevenAfter', { n: 1 }) }] : []),
                              ...(maxStage >= 2 ? [{ value: 2, label: t('text.trading.moveStopToBreakevenAfter', { n: 2 }) }] : []),
                              ...(maxStage >= 3 ? [{ value: 3, label: t('text.trading.moveStopToBreakevenAfter', { n: 3 }) }] : []),
                            ]}
                          />
                        </Form.Item>
                      </Space>
                      {hint && <div style={{ marginTop: 4, fontSize: 12 }}>{hint}</div>}
                    </>
                  );
                }}
              </Form.Item>

              <Divider titlePlacement="left" style={{ marginTop: 8 }}>{t('text.trading.trailingStopTitle')}</Divider>
              <Space size="large" wrap>
                <Form.Item
                  name="initialStopMultiplier"
                  label={t('text.trading.initialStopMultiplier')}
                  tooltip={t('text.trading.initialStopMultiplierTip')}
                >
                  <InputNumber min={0.1} max={20} step={0.1} style={{ width: 150 }} addonAfter="× ATR" placeholder="3.5" />
                </Form.Item>

                <Form.Item
                  name="breakevenActivationMultiplier"
                  label={t('text.trading.breakevenActivationMultiplier')}
                  tooltip={t('text.trading.breakevenActivationMultiplierTip')}
                >
                  <InputNumber min={0.1} max={20} step={0.1} style={{ width: 150 }} addonAfter="× ATR" placeholder="1.8" />
                </Form.Item>

                <Form.Item
                  name="trailingActivationMultiplier"
                  label={t('text.trading.trailingActivationMultiplier')}
                  tooltip={t('text.trading.trailingActivationMultiplierTip')}
                >
                  <InputNumber min={0.1} max={20} step={0.1} style={{ width: 150 }} addonAfter="× ATR" placeholder="2.5" />
                </Form.Item>

                <Form.Item
                  name="trailingDistanceMultiplier"
                  label={t('text.trading.trailingDistanceMultiplier')}
                  tooltip={t('text.trading.trailingDistanceMultiplierTip')}
                >
                  <InputNumber min={0.1} max={20} step={0.1} style={{ width: 150 }} addonAfter="× ATR" placeholder="2.0" />
                </Form.Item>
                <Form.Item
                  name="atrInterval"
                  label={t('text.trading.atrInterval')}
                  tooltip={t('text.trading.atrIntervalTip')}
                >
                  <Select
                    allowClear
                    style={{ width: 120 }}
                    placeholder={t('placeholder.strategy.interval')}
                    options={INTERVAL_OPTIONS}
                  />
                </Form.Item>
              </Space>
            </>
          )}
            </>
          )}
        </Form>
      </Modal>

      {/* 回测面板：关闭即卸载、按策略区分实例，表单默认值和结果不会带到下一次 */}
      {backtestStrategy && backtestVisible && (
        <BacktestPanel
          key={backtestStrategy.id}
          strategyId={backtestStrategy.id}
          strategyName={backtestStrategy.name}
          defaultPositionRatio={backtestStrategy.positionRatio}
          defaultFeeRate={backtestStrategy.feeRate}
          strategy={backtestStrategy}
          canCombine={(() => {
            if ((backtestStrategy.strategyType ?? 'SIGNAL') === 'TARGET') return false;
            if (backtestStrategy.interval !== 'M5') return false;
            if ((backtestStrategy.leverage ?? 1) <= 1) return false;
            const acct = accounts.find((a) => a.id === backtestStrategy.accountId);
            return !!acct && acct.marketType !== 'SPOT';
          })()}
          visible={backtestVisible}
          onClose={() => setBacktestVisible(false)}
        />
      )}

      {/* 4h 趋势分档策略：分档回测面板（POST /admin/backtest/target） */}
      {targetBacktestStrategy && targetBacktestVisible && (
        <TargetBacktestPanel
          strategy={targetBacktestStrategy}
          visible={targetBacktestVisible}
          onClose={() => setTargetBacktestVisible(false)}
        />
      )}

      {/* 4h 趋势分档策略：档位详情弹窗 */}
      {detailStrategy && detailVisible && (
        <TargetDetailModal
          strategy={detailStrategy}
          visible={detailVisible}
          onClose={() => setDetailVisible(false)}
        />
      )}
    </div>
  );
};
