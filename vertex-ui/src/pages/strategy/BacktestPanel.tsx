import { useState, useEffect } from 'react';
import {
  Modal, Form, DatePicker, InputNumber, Button, Table, Statistic,
  Row, Col, Card, Tag, Spin, message, Space, Divider,
  Checkbox, Alert, Progress, Popconfirm, Tooltip, Popover,
} from 'antd';
import {
  ArrowUpOutlined,
  ArrowDownOutlined,
  ExperimentOutlined,
  RobotOutlined,
  DeleteOutlined,
} from '@ant-design/icons';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import {
  backtestApi,
  BacktestResultVO,
  BacktestConfigDTO,
  StrategyVO,
  CombinedBacktestResultVO,
  CombinedBacktestConfigDTO,
} from '../../api/strategy';
import { aiApi, AiBacktestProgress } from '../../api/ai';
import { EquityChart } from '../../components/EquityChart';
import { alignTimeRange, stopLossPctToRatio } from './backtestAlign';
import { tpMakerBacktestBlockReason } from './tpMaker';
import { CombinedBacktestResultView } from './TargetBacktestResult';
import { formatTimestamp } from '../../utils/date';

interface BacktestPanelProps {
  strategyId: string;
  strategyName: string;
  /** 策略配置的仓位比例和手续费率，作为表单默认值（后端以字符串返回） */
  defaultPositionRatio?: number | string | null;
  defaultFeeRate?: number | string | null;
  /** 策略完整配置：合并回测需要 exchange / symbol，5 分钟合约策略才显示“叠加慢腿” */
  strategy?: StrategyVO;
  /** 是否允许叠加慢腿：5 分钟 + 合约 + 杠杆大于 1 的 SIGNAL 策略 */
  canCombine?: boolean;
  visible: boolean;
  onClose: () => void;
}

/**
 * 缓存命中 + AI 进度提示条。
 * - 当结果来自缓存时显示 ⚡ 命中提示 + 清除按钮
 * - 当 AI 分析进行中时轮询进度
 */
const BacktestCacheBar = ({
  result,
  onCleared,
}: {
  result: BacktestResultVO;
  onCleared: () => void;
}) => {
  const { t } = useTranslation();
  const [progress, setProgress] = useState<AiBacktestProgress | null>(null);

  // 仅当 AI 状态为 PENDING/RUNNING 时轮询；否则一次性查询
  useEffect(() => {
    if (!result.cacheKey) return;
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | undefined;

    const fetchOnce = async () => {
      try {
        const res = await aiApi.getBacktestProgress(result.cacheKey!);
        if (cancelled) return;
        const prog = res.data || null;
        setProgress(prog);
        if (prog && (prog.status === 'PENDING' || prog.status === 'RUNNING')) {
          timer = setTimeout(fetchOnce, 3000);
        }
      } catch {
        // 静默
      }
    };
    fetchOnce();
    return () => {
      cancelled = true;
      if (timer) clearTimeout(timer);
    };
  }, [result.cacheKey]);

  const handleClear = async () => {
    if (!result.cacheKey) return;
    try {
      await aiApi.clearBacktestCache(result.cacheKey);
      message.success(t('text.strategy.cacheClear'));
      onCleared();
    } catch {
      message.error(t('text.strategy.aiFailed'));
    }
  };

  const handleRetriggerAi = async () => {
    if (!result.cacheKey) return;
    try {
      const res = await aiApi.retriggerBacktestAnalysis(result.cacheKey);
      if (res.data) {
        message.success(t('text.strategy.aiInProgress'));
        // 立即设置一个 PENDING 进度，触发 useEffect 轮询
        setProgress({
          cacheKey: result.cacheKey,
          strategyId: 0,
          strategyName: '',
          total: result.trades?.length || 0,
          completed: 0,
          failed: 0,
          status: 'PENDING',
          startedAt: Date.now(),
          updatedAt: Date.now(),
          completedAt: null,
          errorMessage: null,
        });
      } else {
        message.warning('已在分析中或不可触发');
      }
    } catch {
      message.error('提交失败（AI 未启用？）');
    }
  };

  const cachedAt = result.cachedAt ? dayjs(Number(result.cachedAt)).format('YYYY-MM-DD HH:mm:ss') : '-';
  const shortKey = result.cacheKey ? result.cacheKey.substring(0, 12) + '…' : '-';

  let aiStatus: React.ReactNode = null;
  if (progress) {
    if (progress.status === 'COMPLETED') {
      aiStatus = (
        <Tag color="green" icon={<RobotOutlined />}>
          {t('text.strategy.aiCompleted')} {progress.completed}/{progress.total}
          {progress.failed > 0 ? ` (${progress.failed})` : ''}
        </Tag>
      );
    } else if (progress.status === 'RUNNING' || progress.status === 'PENDING') {
      const percent = progress.total > 0 ? Math.round((progress.completed / progress.total) * 100) : 0;
      aiStatus = (
        <Space size={6}>
          <RobotOutlined style={{ color: '#1677ff' }} />
          <span>
            {t('text.strategy.aiInProgress')} {progress.completed}/{progress.total}
          </span>
          <Progress percent={percent} size="small" style={{ width: 100 }} />
        </Space>
      );
    } else if (progress.status === 'FAILED') {
      aiStatus = <Tag color="red">{t('text.strategy.aiFailed')}</Tag>;
    }
  }

  return (
    <Alert
      type={result.cached ? 'info' : 'success'}
      showIcon
      style={{ marginBottom: 16 }}
      message={
        <Space size={12} wrap>
          {result.cached ? (
            <span>
              ⚡ {t('text.strategy.cacheHit')} · {t('text.strategy.cacheCreatedAt')}{' '}
              <code>{cachedAt}</code>
            </span>
          ) : (
            <span>
              {t('text.strategy.cacheNew')}（{cachedAt}）
            </span>
          )}
          <Tooltip title={result.cacheKey || ''}>
            <Tag>{t('text.strategy.cacheKey')}: {shortKey}</Tag>
          </Tooltip>
          {aiStatus}
          {(!progress || progress.status === 'COMPLETED' || progress.status === 'FAILED') && (
            <Button
              size="small"
              icon={<RobotOutlined />}
              type="link"
              onClick={handleRetriggerAi}
            >
              {t('text.strategy.aiReAnalyze')}
            </Button>
          )}
          <Popconfirm
            title={t('text.strategy.cacheClearConfirm')}
            onConfirm={handleClear}
          >
            <Button size="small" icon={<DeleteOutlined />} type="link">
              {t('text.strategy.cacheClear')}
            </Button>
          </Popconfirm>
        </Space>
      }
    />
  );
};

/** 挂单回测的笔数，或没按挂单回测的原因 */
const TpMakerSummary = ({ result }: {
  result: Pick<BacktestResultVO, 'tpMaker' | 'makerFeeRate' | 'tpMakerFills' | 'tpMakerNote'>;
}) => {
  const { t } = useTranslation();
  if (result.tpMakerNote) {
    return <Alert type="warning" showIcon style={{ marginBottom: 16 }} message={result.tpMakerNote} />;
  }
  if (!result.tpMaker) return null;
  return (
    <Alert type="info" showIcon style={{ marginBottom: 16 }}
      message={t('text.strategy.tpMakerSummary', {
        count: result.tpMakerFills ?? 0, fee: String(result.makerFeeRate),
      })}
      description={t('text.strategy.tpMakerBacktestTip')} />
  );
};

/**
 * 单笔 trade 的 AI 解读 Popover。
 * 点击 🤖 按钮，请求 AiTradeAnalysis 并弹出 quality / verdict / factors / summary。
 */
const TradeAiPopover = ({ cacheKey, tradeIndex }: { cacheKey: string; tradeIndex: number }) => {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [loading, setLoading] = useState(false);
  const [data, setData] = useState<import('../../api/ai').AiTradeAnalysis | null>(null);

  const fetchOnOpen = async (newOpen: boolean) => {
    setOpen(newOpen);
    if (!newOpen || data) return;
    setLoading(true);
    try {
      const res = await aiApi.getBacktestTrade(cacheKey, tradeIndex);
      setData(res.data || null);
    } catch {
      // 静默
    } finally {
      setLoading(false);
    }
  };

  const content = (() => {
    if (loading) return <Spin size="small" />;
    if (!data) return <span style={{ color: '#999' }}>{t('text.strategy.tradeAiNoData')}</span>;
    if (data.errorMessage) {
      return <span style={{ color: '#ff4d4f' }}>{t('text.strategy.aiFailed')}: {data.errorMessage}</span>;
    }
    const verdictColor: Record<string, string> = {
      GOOD_ENTRY: 'green', LATE_ENTRY: 'orange', FALSE_SIGNAL: 'red',
      GOOD_EXIT: 'green', EARLY_EXIT: 'orange', BAD_STOP_LOSS: 'red',
      LUCKY_PROFIT: 'gold',
    };
    return (
      <div style={{ maxWidth: 360 }}>
        <Space size={6} style={{ marginBottom: 6 }}>
          <Tag color={data.verdict ? verdictColor[data.verdict] : 'default'}>
            {data.verdict
              ? t(`text.strategy.aiVerdict.${data.verdict}`, { defaultValue: data.verdict })
              : '-'}
          </Tag>
          <span>{t('text.strategy.aiConfidence')}:</span>
          <Progress percent={Math.round((data.quality || 0) * 100)} size="small" style={{ width: 80 }} />
        </Space>
        {data.summary && (
          <div style={{ marginBottom: 6, padding: '4px 8px', background: '#fafafa', borderRadius: 4 }}>
            {data.summary}
          </div>
        )}
        {data.entryFactors && data.entryFactors.length > 0 && (
          <div style={{ marginBottom: 4 }}>
            <strong>{t('text.strategy.tradeAiEntry')}:</strong>
            <ul style={{ margin: '2px 0 0 18px', paddingLeft: 0 }}>
              {data.entryFactors.map((f, i) => <li key={i}>{f}</li>)}
            </ul>
          </div>
        )}
        {data.exitFactors && data.exitFactors.length > 0 && (
          <div style={{ marginBottom: 4 }}>
            <strong>{t('text.strategy.tradeAiExit')}:</strong>
            <ul style={{ margin: '2px 0 0 18px', paddingLeft: 0 }}>
              {data.exitFactors.map((f, i) => <li key={i}>{f}</li>)}
            </ul>
          </div>
        )}
        {data.improvements && data.improvements.length > 0 && (
          <div>
            <strong style={{ color: '#1677ff' }}>{t('text.strategy.tradeAiSuggestions')}:</strong>
            <ul style={{ margin: '2px 0 0 18px', paddingLeft: 0, color: '#1677ff' }}>
              {data.improvements.map((f, i) => <li key={i}>{f}</li>)}
            </ul>
          </div>
        )}
      </div>
    );
  })();

  return (
    <Popover
      content={content}
      title={
        <>
          <RobotOutlined /> Trade #{tradeIndex + 1} · {t('text.strategy.aiSummary')}
        </>
      }
      trigger="click"
      open={open}
      onOpenChange={fetchOnOpen}
      placement="leftTop"
    >
      <Button size="small" icon={<RobotOutlined />} type="text" />
    </Popover>
  );
};

export const BacktestPanel = ({
  strategyId, strategyName, defaultPositionRatio, defaultFeeRate,
  strategy, canCombine = false, visible, onClose,
}: BacktestPanelProps) => {
  const { t } = useTranslation();
  const [form] = Form.useForm();
  const [loading, setLoading] = useState(false);
  const [result, setResult] = useState<BacktestResultVO | null>(null);
  // 叠加慢腿（合并回测）：勾选状态只以表单为准；不勾选时完全不改变原回测请求和结果
  const combineSlow = Form.useWatch('combineSlow', form);
  const [combinedResult, setCombinedResult] = useState<CombinedBacktestResultVO | null>(null);
  const [alignedRange, setAlignedRange] = useState<{ start: number; end: number } | null>(null);
  const combineEnabled = canCombine && !!combineSlow;
  // 不适用时置灰且不发送 tpMaker：后端按跟随策略处理，并在结果里说明
  const makerBlocked = tpMakerBacktestBlockReason(strategy);
  const makerChecked = Form.useWatch('tpMaker', form);
  const makerParams = (values: Record<string, unknown>) => (makerBlocked
    ? {}
    : {
        tpMaker: !!values.tpMaker,
        ...(values.tpMaker ? { makerFeeRate: values.makerFeeRate as number | undefined } : {}),
      });

  /** 合并回测：走 /admin/backtest/combined，慢腿参数与慢腿单独回测相同，开始/结束时间自动对齐 UTC 4h */
  const handleRunCombined = async (values: Record<string, unknown>) => {
    const range = values.timeRange as { valueOf: () => number }[];
    const { startTime, endTime } = alignTimeRange(range[0].valueOf(), range[1].valueOf());
    if (endTime <= startTime) {
      message.error(t('text.strategy.timeRangeInvalid'));
      return;
    }
    setAlignedRange({ start: startTime, end: endTime });
    setLoading(true);
    setResult(null);
    setCombinedResult(null);
    try {
      const stopLossRatio = stopLossPctToRatio(values.slowStopLossPct as number | undefined);
      const payload: CombinedBacktestConfigDTO = {
        strategyId,
        exchange: strategy?.exchange,
        symbol: strategy?.symbol ?? '',
        startTime,
        endTime,
        initialCapital: values.initialCapital as number | undefined,
        fastPositionRatio: values.positionRatio as number | undefined,
        fastFeeRate: values.feeRate as number | undefined,
        fastSlippageRate: values.slippageRate as number | undefined,
        positionRatio: Number(values.slowPositionRatio),
        leverage: Number(values.slowLeverage),
        feeRate: Number(values.slowFeeRate),
        slippageRate: Number(values.slowSlippageRate),
        ...(stopLossRatio === null ? {} : { stopLossRatio }),
        ...makerParams(values),
      };
      const response = await backtestApi.combined(payload);
      if (response.code === 200 && response.data) {
        setCombinedResult(response.data);
        message.success(t('message.strategy.backtestSuccess'));
      } else {
        message.error(response.message || t('message.strategy.backtestFailed'));
      }
    } catch {
      // 请求拦截器已弹出后端错误
    } finally {
      setLoading(false);
    }
  };

  const handleRun = async () => {
    try {
      const values = await form.validateFields();
      if (combineEnabled) {
        await handleRunCombined(values as Record<string, unknown>);
        return;
      }
      setCombinedResult(null);
      setAlignedRange(null);
      setLoading(true);
      setResult(null);

      const config: BacktestConfigDTO = {
        strategyId,
        startTime: values.timeRange[0].valueOf(),
        endTime: values.timeRange[1].valueOf(),
        initialCapital: values.initialCapital,
        positionRatio: values.positionRatio,
        feeRate: values.feeRate,
        slippageRate: values.slippageRate,
        enableAiAnalysis: !!values.enableAiAnalysis,
        forceRefresh: !!values.forceRefresh,
        ...makerParams(values),
      };

      const response = await backtestApi.run(config);
      if (response.code === 200) {
        setResult(response.data);
        if (response.data?.cached) {
          message.success(t('text.strategy.cacheHit'));
        } else {
          message.success(t('message.strategy.backtestSuccess'));
        }
      } else {
        message.error(response.message || t('message.strategy.backtestFailed'));
      }
    } catch {
      message.error(t('message.strategy.backtestFailed'));
    } finally {
      setLoading(false);
    }
  };

  const tradeColumns = [
    {
      title: t('text.strategy.entryTime'),
      dataIndex: 'entryTime',
      key: 'entryTime',
      width: 160,
      render: (v: number | string) => dayjs(Number(v)).format('YYYY-MM-DD HH:mm'),
    },
    {
      title: t('text.strategy.exitTime'),
      dataIndex: 'exitTime',
      key: 'exitTime',
      width: 160,
      render: (v: number | string) => dayjs(Number(v)).format('YYYY-MM-DD HH:mm'),
    },
    {
      title: t('text.strategy.direction'),
      dataIndex: 'type',
      key: 'type',
      width: 70,
      render: (v: string) => (
        <Tag color={v === 'LONG' ? 'success' : 'blue'}>{v ?? '-'}</Tag>
      ),
    },
    {
      title: t('text.strategy.entryPrice'),
      dataIndex: 'entryPrice',
      key: 'entryPrice',
      width: 120,
      render: (v: string) => (v != null && v !== '') ? Number(v).toFixed(6) : '-',
    },
    {
      title: t('text.strategy.exitPrice'),
      dataIndex: 'exitPrice',
      key: 'exitPrice',
      width: 120,
      render: (v: string) => (v != null && v !== '') ? Number(v).toFixed(6) : '-',
    },
    {
      title: t('text.strategy.quantity'),
      dataIndex: 'quantity',
      key: 'quantity',
      width: 120,
      render: (v: string) => parseFloat(v).toFixed(6),
    },
    {
      title: t('text.strategy.profit'),
      dataIndex: 'profit',
      key: 'profit',
      width: 100,
      render: (v: string) => {
        const num = parseFloat(v);
        return (
          <span style={{ color: num >= 0 ? '#52c41a' : '#ff4d4f', fontWeight: 600 }}>
            {num >= 0 ? '+' : ''}{v}
          </span>
        );
      },
    },
    {
      title: t('text.strategy.profitPercent'),
      dataIndex: 'profitPercent',
      key: 'profitPercent',
      width: 90,
      render: (v: string) => {
        const num = parseFloat(v);
        return (
          <Tag color={num >= 0 ? 'success' : 'error'}>
            {num >= 0 ? '+' : ''}{v}%
          </Tag>
        );
      },
    },
    {
      title: t('text.strategy.tradeFee'),
      dataIndex: 'fee',
      key: 'fee',
      width: 90,
      render: (v?: string | null) => (v == null ? '-' : parseFloat(v).toFixed(2)),
    },
    {
      title: t('text.strategy.tradeFunding'),
      dataIndex: 'funding',
      key: 'funding',
      width: 90,
      render: (v?: string | null) => (v == null ? '-' : parseFloat(v).toFixed(2)),
    },
    {
      title: t('text.strategy.exitReason'),
      dataIndex: 'exitReason',
      key: 'exitReason',
      width: 90,
      render: (v: string) => {
        const colorMap: Record<string, string> = {
          SIGNAL:           'blue',
          STOP_LOSS:        'error',
          TAKE_PROFIT:      'success',
          END_OF_BACKTEST:  'default',
        };
        const labelKey: Record<string, string> = {
          SIGNAL:           'text.strategy.exitReasonSignal',
          STOP_LOSS:        'text.strategy.exitReasonStopLoss',
          TAKE_PROFIT:      'text.strategy.exitReasonTakeProfit',
          END_OF_BACKTEST:  'text.strategy.exitReasonEnd',
        };
        return v
          ? <Tag color={colorMap[v] ?? 'default'}>{t(labelKey[v] ?? v)}</Tag>
          : '-';
      },
    },
    ...(result?.tpMaker ? [{
      title: t('text.strategy.exitMethod'),
      dataIndex: 'exitMethod',
      key: 'exitMethod',
      width: 120,
      render: (v: string | undefined, r: { exitFeeRate?: string | number | null }) => (
        <Tag color={v === 'MAKER' ? 'success' : 'default'}>
          {t(v === 'MAKER' ? 'text.strategy.exitMethodMaker' : 'text.strategy.exitMethodTaker')}
          {r.exitFeeRate != null ? ` ${Number(r.exitFeeRate)}` : ''}
        </Tag>
      ),
    }] : []),
    {
      title: 'AI',
      key: 'aiAnalysis',
      width: 60,
      render: (_: unknown, __: unknown, index: number) => (
        result?.cacheKey
          ? <TradeAiPopover cacheKey={result.cacheKey} tradeIndex={index} />
          : <span style={{ color: '#ccc' }}>-</span>
      ),
    },
  ];

  return (
    <Modal
      title={
        <Space>
          <ExperimentOutlined />
          {t('text.strategy.backtestTitle')} - {strategyName}
        </Space>
      }
      open={visible}
      onCancel={onClose}
      width={1100}
      footer={null}
      destroyOnClose
    >
      {/* 配置表单 */}
      <Form form={form} layout="inline" style={{ marginBottom: 20 }}>
        <Form.Item
          name="timeRange"
          label={t('text.strategy.timeRange')}
          rules={[{ required: true, message: t('placeholder.common.select') }]}
        >
          <DatePicker.RangePicker
            showTime={{
              defaultValue: [
                dayjs('00:00:00', 'HH:mm:ss'),
                dayjs('23:59:59', 'HH:mm:ss'),
              ],
            }}
            style={{ width: 340 }}
          />
        </Form.Item>
        <Space.Compact style={{ marginLeft: 8 }}>
          <Button onClick={() => form.setFieldValue('timeRange', [dayjs().subtract(7, 'day').startOf('day'), dayjs().endOf('day')])}>
            {t('text.strategy.backtestPreset7d')}
          </Button>
          <Button onClick={() => form.setFieldValue('timeRange', [dayjs().subtract(30, 'day').startOf('day'), dayjs().endOf('day')])}>
            {t('text.strategy.backtestPreset30d')}
          </Button>
          <Button onClick={() => form.setFieldValue('timeRange', [dayjs().subtract(90, 'day').startOf('day'), dayjs().endOf('day')])}>
            {t('text.strategy.backtestPreset90d')}
          </Button>
        </Space.Compact>
        <Form.Item name="initialCapital" label={t('text.strategy.initialCapital')} initialValue={10000}>
          <InputNumber min={100} step={1000} style={{ width: 110 }} addonAfter="U" />
        </Form.Item>
        <Form.Item name="positionRatio" label={t('text.strategy.positionRatio')} initialValue={Number(defaultPositionRatio ?? 1)}>
          <InputNumber min={0.01} max={1} step={0.01} style={{ width: 90 }} />
        </Form.Item>
        <Form.Item name="feeRate" label={t('text.strategy.feeRate')} initialValue={Number(defaultFeeRate ?? 0.0005)}>
          <InputNumber min={0} max={0.01} step={0.0001} style={{ width: 90 }} />
        </Form.Item>
        <Form.Item name="slippageRate" label={t('text.strategy.slippageRate')} initialValue={0.0002}>
          <InputNumber min={0} max={0.01} step={0.0001} style={{ width: 90 }} />
        </Form.Item>
        {makerBlocked ? (
          <Form.Item>
            <Tooltip title={t(makerBlocked)}>
              <Checkbox disabled checked={false}>{t('text.strategy.tpMakerBacktest')}</Checkbox>
            </Tooltip>
          </Form.Item>
        ) : (
          <>
            <Form.Item name="tpMaker" valuePropName="checked" initialValue={!!strategy?.tpMakerEnabled}>
              <Checkbox>
                <Tooltip title={t('text.strategy.tpMakerBacktestTip')}>
                  {t('text.strategy.tpMakerBacktest')}
                </Tooltip>
              </Checkbox>
            </Form.Item>
            {makerChecked && (
              <Form.Item name="makerFeeRate" label={t('text.strategy.makerFeeRate')}
                initialValue={Number(strategy?.tpMakerFeeRate ?? 0.0002)}>
                <InputNumber min={0} max={0.01} step={0.0001} style={{ width: 100 }} />
              </Form.Item>
            )}
          </>
        )}
        {/*
         * 注意：Antd Form.Item 会给「直接子节点」注入 checked/onChange。
         * 之前 Tooltip 作为直接子节点吞掉了这两个 prop → Checkbox 是 uncontrolled，
         * 用户勾选后 form 拿到的一直是 initialValue=false，导致 forceRefresh /
         * enableAiAnalysis 提交上去永远是 false。
         * 修法：Tooltip 移到 Checkbox 的 children 里，Form.Item 直接绑到 Checkbox。
         */}
        {!combineEnabled && (
          <>
            <Form.Item name="enableAiAnalysis" valuePropName="checked" initialValue={false}>
              <Checkbox>
                <Tooltip title={t('text.strategy.enableAiAnalysisTip')}>
                  {t('text.strategy.enableAiAnalysis')}
                </Tooltip>
              </Checkbox>
            </Form.Item>
            <Form.Item name="forceRefresh" valuePropName="checked" initialValue={false}>
              <Checkbox>
                <Tooltip title={t('text.strategy.forceRefreshTip')}>
                  {t('text.strategy.forceRefresh')}
                </Tooltip>
              </Checkbox>
            </Form.Item>
          </>
        )}
        {canCombine && (
          <Form.Item name="combineSlow" valuePropName="checked" initialValue={false}>
            <Checkbox onChange={(e) => {
              if (!e.target.checked) {
                setCombinedResult(null);
                setAlignedRange(null);
              }
            }}>
              <Tooltip title={t('text.strategy.combinedEnableTip')}>
                {t('text.strategy.combinedEnable')}
              </Tooltip>
            </Checkbox>
          </Form.Item>
        )}
        <Form.Item>
          <Button type="primary" onClick={handleRun} loading={loading} icon={<ExperimentOutlined />}>
            {t('text.strategy.runBacktest')}
          </Button>
        </Form.Item>
        {combineEnabled && (
          <div style={{ flexBasis: '100%', width: '100%', marginTop: 4 }}>
            <Divider plain style={{ margin: '4px 0 10px', fontSize: 12 }}>
              {t('text.strategy.slowLegParams')}
            </Divider>
            <Space wrap size="large">
              <Form.Item
                name="slowPositionRatio"
                label={t('text.strategy.positionRatio')}
                initialValue={0.26}
                tooltip={t('text.trading.positionRatioTip')}
                rules={[{ required: true, message: t('placeholder.common.select') }]}
              >
                <InputNumber min={0.01} max={1} step={0.01} style={{ width: 100 }} />
              </Form.Item>
              <Form.Item
                name="slowLeverage"
                label={t('text.trading.leverage')}
                initialValue={2}
                rules={[{ required: true, message: t('placeholder.common.select') }]}
              >
                <InputNumber min={1} max={125} step={1} style={{ width: 100 }} addonAfter="x" />
              </Form.Item>
              <Form.Item
                name="slowFeeRate"
                label={t('text.strategy.feeRate')}
                initialValue={0.0005}
                rules={[{ required: true, message: t('placeholder.common.select') }]}
              >
                <InputNumber min={0} max={1} step={0.0001} style={{ width: 110 }} />
              </Form.Item>
              <Form.Item
                name="slowSlippageRate"
                label={t('text.strategy.slippageRate')}
                initialValue={0.0002}
                rules={[{ required: true, message: t('placeholder.common.select') }]}
              >
                <InputNumber min={0} max={1} step={0.0001} style={{ width: 110 }} />
              </Form.Item>
              <Form.Item
                name="slowStopLossPct"
                label={t('text.strategy.stopLossPctLabel')}
                initialValue={8}
                tooltip={t('text.strategy.stopLossPctTip')}
              >
                <InputNumber min={0} max={50} step={0.5} style={{ width: 120 }} addonAfter="%" placeholder={t('text.trading.disabled')} />
              </Form.Item>
            </Space>
            <div style={{ color: '#999', fontSize: 12 }}>{t('text.strategy.timeAlignTip')}</div>
          </div>
        )}
      </Form>

      {combineEnabled && alignedRange && (
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 16 }}
          message={t('text.strategy.timeRangeAligned', {
            start: formatTimestamp(alignedRange.start, 'YYYY-MM-DD HH:mm'),
            end: formatTimestamp(alignedRange.end, 'YYYY-MM-DD HH:mm'),
          })}
        />
      )}

      {/* 缓存命中 + AI 进度提示条 */}
      {result?.cacheKey && (
        <BacktestCacheBar result={result} onCleared={() => setResult(null)} />
      )}

      <Spin spinning={loading}>
        {combinedResult && (
          <>
            <TpMakerSummary result={combinedResult} />
            <CombinedBacktestResultView result={combinedResult} />
          </>
        )}
        {result && (
          <>
            <TpMakerSummary result={result} />
            {result.priceSource === 'SPOT_FALLBACK' && (
              <Alert type="warning" showIcon style={{ marginBottom: 16 }}
                message={t('text.strategy.backtestSpotFallback')} />
            )}

            {/* 统计卡片 */}
            <Row gutter={[16, 16]} style={{ marginBottom: 20 }}>
              <Col span={4}>
                <Card size="small">
                  <Statistic
                    title={t('text.strategy.returnRate')}
                    value={result.returnRate}
                    suffix="%"
                    precision={2}
                    valueStyle={{ color: parseFloat(result.returnRate) >= 0 ? '#52c41a' : '#ff4d4f' }}
                    prefix={parseFloat(result.returnRate) >= 0 ? <ArrowUpOutlined /> : <ArrowDownOutlined />}
                  />
                </Card>
              </Col>
              <Col span={4}>
                <Card size="small">
                  <Statistic title={t('text.strategy.winRate')} value={result.winRate} suffix="%" precision={2} />
                </Card>
              </Col>
              <Col span={4}>
                <Card size="small">
                  <Statistic title={t('text.strategy.profitLossRatio')} value={result.profitLossRatio} precision={2} />
                </Card>
              </Col>
              <Col span={4}>
                <Card size="small">
                  <Statistic
                    title={t('text.strategy.maxDrawdown')}
                    value={result.maxDrawdown}
                    suffix="%"
                    precision={2}
                    valueStyle={{ color: '#ff4d4f' }}
                  />
                </Card>
              </Col>
              <Col span={4}>
                <Card size="small">
                  <Statistic title={t('text.strategy.sharpeRatio')} value={result.sharpeRatio} precision={2} />
                </Card>
              </Col>
              <Col span={4}>
                <Card size="small">
                  <Statistic
                    title={t('text.strategy.totalTrades')}
                    value={result.totalTrades}
                    suffix={
                      <span style={{ fontSize: 12, color: '#999' }}>
                        ({result.winningTrades}W / {result.losingTrades}L)
                      </span>
                    }
                  />
                </Card>
              </Col>
            </Row>

            {/* 资金曲线 */}
            <Card
              title={t('text.strategy.equityCurve')}
              size="small"
              style={{ marginBottom: 20 }}
              extra={
                <Space size="small" style={{ fontSize: 12, color: '#999' }} wrap>
                  <span>{t('text.strategy.backtestTimeRange')}: {dayjs(Number(result.startTime)).format('YYYY-MM-DD HH:mm')} ~ {dayjs(Number(result.endTime)).format('YYYY-MM-DD HH:mm')}</span>
                  <Divider type="vertical" />
                  <span>{t('text.strategy.initialCapital')}: {result.initialCapital}</span>
                  <Divider type="vertical" />
                  <span>{t('text.strategy.finalCapital')}: {result.finalCapital}</span>
                  {result.totalFee != null && (
                    <>
                      <Divider type="vertical" />
                      <span>{t('text.strategy.totalFee')}: {result.totalFee}</span>
                      <Divider type="vertical" />
                      <span>{t('text.strategy.totalFunding')}: {result.totalFunding}</span>
                    </>
                  )}
                  <Divider type="vertical" />
                  <span style={{ color: parseFloat(result.totalProfit) >= 0 ? '#52c41a' : '#ff4d4f', fontWeight: 600 }}>
                    {t('text.strategy.totalProfit')}: {parseFloat(result.totalProfit) >= 0 ? '+' : ''}{result.totalProfit}
                  </span>
                </Space>
              }
            >
              <EquityChart data={result.equityCurve} />
            </Card>

            {/* 交易记录 */}
            <Card title={t('text.strategy.tradeRecords')} size="small">
              <Table
                dataSource={result.trades}
                columns={tradeColumns}
                rowKey={(_, i) => String(i)}
                size="small"
                pagination={{ pageSize: 10, showTotal: (total) => `共 ${total} 条` }}
                scroll={{ x: 1080 }}
              />
            </Card>
          </>
        )}

        {!result && !combinedResult && !loading && (
          <div style={{ textAlign: 'center', padding: '60px 0', color: '#999' }}>
            <ExperimentOutlined style={{ fontSize: 48, marginBottom: 16, display: 'block' }} />
            <p>配置回测参数后点击"执行回测"开始</p>
            <p style={{ fontSize: 12, marginTop: 8 }}>{t('text.strategy.backtestTip')}</p>
          </div>
        )}
      </Spin>
    </Modal>
  );
};
