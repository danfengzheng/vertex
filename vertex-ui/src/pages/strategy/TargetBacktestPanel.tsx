import { useState } from 'react';
import { Alert, Button, DatePicker, Form, InputNumber, Modal, Space, Spin, message } from 'antd';
import { ExperimentOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import {
  backtestApi,
  type StrategyVO,
  type TargetBacktestConfigDTO,
  type TargetBacktestResultVO,
} from '../../api/strategy';
import { alignTimeRange, stopLossPctToRatio } from './backtestAlign';
import { TargetBacktestResultView } from './TargetBacktestResult';
import { formatTimestamp } from '../../utils/date';

interface TargetBacktestPanelProps {
  strategy: StrategyVO;
  visible: boolean;
  onClose: () => void;
}

/**
 * 4h 趋势分档（TARGET）策略的回测面板。
 * 只调用 POST /admin/backtest/target，不走 /admin/backtest/run（旧回测接口会拒绝 TARGET 策略）。
 */
export const TargetBacktestPanel = ({ strategy, visible, onClose }: TargetBacktestPanelProps) => {
  const { t } = useTranslation();
  const [form] = Form.useForm();
  const [loading, setLoading] = useState(false);
  const [result, setResult] = useState<TargetBacktestResultVO | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [alignedRange, setAlignedRange] = useState<{ start: number; end: number } | null>(null);

  // 默认取策略配置（与页面上回测表单的单位换算：策略 stopLossPct=8 → 回测 stopLossRatio=0.08）
  const defaultCapital = strategy.initialCapital != null ? Number(strategy.initialCapital) : 10000;
  const defaultRatio = strategy.positionRatio != null ? Number(strategy.positionRatio) : 0.26;
  const defaultLeverage = strategy.leverage != null ? Number(strategy.leverage) : 2;
  const defaultFee = strategy.feeRate != null ? Number(strategy.feeRate) : 0.0005;
  const defaultStopPct = strategy.stopLossPct != null ? Number(strategy.stopLossPct) : undefined;

  const handleRun = async () => {
    let values;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    const { startTime, endTime } = alignTimeRange(values.timeRange[0].valueOf(), values.timeRange[1].valueOf());
    if (endTime <= startTime) {
      message.error(t('text.strategy.timeRangeInvalid'));
      return;
    }
    setAlignedRange({ start: startTime, end: endTime });
    setLoading(true);
    setResult(null);
    setError(null);
    try {
      const stopLossRatio = stopLossPctToRatio(values.stopLossPct);
      const config: TargetBacktestConfigDTO = {
        exchange: strategy.exchange,
        symbol: strategy.symbol,
        startTime,
        endTime,
        positionRatio: Number(values.positionRatio),
        leverage: Number(values.leverage),
        feeRate: Number(values.feeRate),
        slippageRate: Number(values.slippageRate),
        initialCapital: Number(values.initialCapital),
        ...(stopLossRatio === null ? {} : { stopLossRatio }),
      };
      const response = await backtestApi.target(config);
      if (response.code === 200 && response.data) {
        setResult(response.data);
        message.success(t('message.strategy.backtestSuccess'));
      } else {
        setError(response.message || t('message.strategy.backtestFailed'));
      }
    } catch (err) {
      // 请求拦截器已经弹出后端返回的错误；这里在面板内再显示一份，避免用户错过
      setError(err instanceof Error ? err.message : t('message.strategy.backtestFailed'));
    } finally {
      setLoading(false);
    }
  };

  return (
    <Modal
      title={
        <Space>
          <ExperimentOutlined />
          {t('text.strategy.targetBacktestTitle')} - {strategy.name}
        </Space>
      }
      open={visible}
      onCancel={onClose}
      width={1100}
      footer={null}
      destroyOnHidden
    >
      <Form
        form={form}
        layout="inline"
        style={{ marginBottom: 12 }}
      >
        <Form.Item
          name="timeRange"
          label={t('text.strategy.timeRange')}
          rules={[{ required: true, message: t('placeholder.common.select') }]}
        >
          <DatePicker.RangePicker
            showTime={{
              defaultValue: [dayjs('00:00:00', 'HH:mm:ss'), dayjs('23:59:59', 'HH:mm:ss')],
            }}
            style={{ width: 340 }}
          />
        </Form.Item>
        <Space.Compact style={{ marginLeft: 8, marginBottom: 16 }}>
          <Button onClick={() => form.setFieldValue('timeRange', [dayjs().subtract(30, 'day').startOf('day'), dayjs()])}>
            {t('text.strategy.backtestPreset30d')}
          </Button>
          <Button onClick={() => form.setFieldValue('timeRange', [dayjs().subtract(90, 'day').startOf('day'), dayjs()])}>
            {t('text.strategy.backtestPreset90d')}
          </Button>
          <Button onClick={() => form.setFieldValue('timeRange', [dayjs().subtract(1, 'year').startOf('day'), dayjs()])}>
            {t('text.strategy.backtestPreset1y')}
          </Button>
          <Button onClick={() => form.setFieldValue('timeRange', [dayjs().subtract(2, 'year').startOf('day'), dayjs()])}>
            {t('text.strategy.backtestPreset2y')}
          </Button>
        </Space.Compact>
        <Form.Item
          name="initialCapital"
          label={t('text.strategy.initialCapital')}
          initialValue={defaultCapital}
          rules={[{ required: true, message: t('placeholder.common.select') }]}
        >
          <InputNumber min={1} step={1000} style={{ width: 130 }} addonAfter="U" />
        </Form.Item>
        <Form.Item
          name="positionRatio"
          label={t('text.strategy.positionRatio')}
          initialValue={defaultRatio}
          tooltip={t('text.trading.positionRatioTip')}
          rules={[{ required: true, message: t('placeholder.common.select') }]}
        >
          <InputNumber min={0.01} max={1} step={0.01} style={{ width: 100 }} />
        </Form.Item>
        <Form.Item
          name="leverage"
          label={t('text.trading.leverage')}
          initialValue={defaultLeverage}
          rules={[{ required: true, message: t('placeholder.common.select') }]}
        >
          <InputNumber min={1} max={125} step={1} style={{ width: 100 }} addonAfter="x" />
        </Form.Item>
        <Form.Item
          name="feeRate"
          label={t('text.strategy.feeRate')}
          initialValue={defaultFee}
          rules={[{ required: true, message: t('placeholder.common.select') }]}
        >
          <InputNumber min={0} max={1} step={0.0001} style={{ width: 110 }} />
        </Form.Item>
        <Form.Item
          name="slippageRate"
          label={t('text.strategy.slippageRate')}
          initialValue={0.0002}
          rules={[{ required: true, message: t('placeholder.common.select') }]}
        >
          <InputNumber min={0} max={1} step={0.0001} style={{ width: 110 }} />
        </Form.Item>
        <Form.Item
          name="stopLossPct"
          label={t('text.strategy.stopLossPctLabel')}
          initialValue={defaultStopPct}
          tooltip={t('text.strategy.stopLossPctTip')}
        >
          <InputNumber min={0} max={50} step={0.5} style={{ width: 120 }} addonAfter="%" placeholder={t('text.trading.disabled')} />
        </Form.Item>
        <Form.Item>
          <Button type="primary" onClick={handleRun} loading={loading} icon={<ExperimentOutlined />}>
            {t('text.strategy.runBacktest')}
          </Button>
        </Form.Item>
      </Form>
      <div style={{ color: '#999', fontSize: 12, marginBottom: 16 }}>{t('text.strategy.timeAlignTip')}</div>

      {alignedRange && (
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
      {error && (
        <Alert type="error" showIcon style={{ marginBottom: 16 }} message={error} />
      )}

      <Spin spinning={loading}>
        {result && <TargetBacktestResultView result={result} />}
        {!result && !loading && !error && (
          <div style={{ textAlign: 'center', padding: '50px 0', color: '#999' }}>
            <ExperimentOutlined style={{ fontSize: 48, marginBottom: 16, display: 'block' }} />
            <p>{t('text.strategy.targetBacktestTip')}</p>
          </div>
        )}
      </Spin>
    </Modal>
  );
};
