import { Alert, Card, Col, Divider, Row, Space, Statistic, Table, Tag } from 'antd';
import { useTranslation } from 'react-i18next';
import { EquityChart } from '../../components/EquityChart';
import { formatTimestamp } from '../../utils/date';
import type {
  CombinedBacktestResultVO,
  TargetBacktestResultVO,
  TargetRebalanceRecord,
} from '../../api/strategy';

/** 两位小数展示；空值显示 - */
function num(value: string | number | null | undefined, digits = 2): string {
  if (value === null || value === undefined || value === '') return '-';
  const n = Number(value);
  return Number.isFinite(n) ? n.toFixed(digits) : String(value);
}

/** 去掉多余的尾随 0（数量/价格/持仓用） */
function trim(value: string | number | null | undefined, digits = 6): string {
  if (value === null || value === undefined || value === '') return '-';
  const n = Number(value);
  return Number.isFinite(n) ? Number(n.toFixed(digits)).toString() : String(value);
}

function signed(value: string | number | null | undefined, digits = 6): string {
  if (value === null || value === undefined || value === '') return '-';
  const n = Number(value);
  if (!Number.isFinite(n)) return String(value);
  const text = Number(Math.abs(n).toFixed(digits)).toString();
  return n > 0 ? `+${text}` : n < 0 ? `-${text}` : '0';
}

const profitColor = (value: string | number | null | undefined): string | undefined => {
  if (value === null || value === undefined || value === '') return undefined;
  const n = Number(value);
  if (!Number.isFinite(n) || n === 0) return undefined;
  return n > 0 ? '#52c41a' : '#ff4d4f';
};

interface StatCardProps {
  title: string;
  value: string | number | null | undefined;
  suffix?: string;
  color?: string;
  precision?: number;
}

const StatCard = ({ title, value, suffix, color, precision = 2 }: StatCardProps) => (
  <Col xs={12} sm={8} md={6}>
    <Card size="small">
      <Statistic
        title={title}
        value={value === null || value === undefined || value === '' ? '-' : value}
        suffix={suffix}
        precision={precision}
        valueStyle={color ? { color } : undefined}
      />
    </Card>
  </Col>
);

/** 回测调仓/平仓明细表（慢腿回测与合并回测共用） */
export const RebalanceResultTable = ({ records }: { records: TargetRebalanceRecord[] }) => {
  const { t } = useTranslation();

  const reasonMeta = (reason: string): { color: string; label: string } => {
    switch (reason) {
      case 'INITIAL':
        return { color: 'blue', label: t('text.strategy.rebalanceReasonInitial') };
      case 'REBALANCE':
        return { color: 'geekblue', label: t('text.strategy.rebalanceReasonRebalance') };
      case 'STOP_LOSS':
        return { color: 'error', label: t('text.strategy.rebalanceReasonStopLoss') };
      case 'END_OF_BACKTEST':
        return { color: 'default', label: t('text.strategy.rebalanceReasonEnd') };
      default:
        return { color: 'default', label: '-' };
    }
  };

  const columns = [
    {
      title: t('text.strategy.targetBarTime'),
      dataIndex: 'time',
      key: 'time',
      width: 160,
      render: (v: number) => formatTimestamp(v, 'YYYY-MM-DD HH:mm'),
    },
    {
      title: t('text.strategy.rebalanceType'),
      key: 'reason',
      width: 110,
      render: (_: unknown, r: TargetRebalanceRecord) => {
        const meta = reasonMeta(r.reason);
        return <Tag color={meta.color}>{meta.label}</Tag>;
      },
    },
    {
      title: t('text.strategy.targetFromLevel'),
      dataIndex: 'fromLevel',
      key: 'fromLevel',
      width: 100,
    },
    {
      title: t('text.strategy.targetToLevel'),
      dataIndex: 'toLevel',
      key: 'toLevel',
      width: 100,
    },
    {
      title: t('text.trading.quantity'),
      dataIndex: 'quantity',
      key: 'quantity',
      width: 120,
      render: (v: string) => {
        const n = Number(v);
        return (
          <span style={{ color: n > 0 ? '#52c41a' : n < 0 ? '#ff4d4f' : undefined, fontWeight: 600 }}>
            {signed(v, 8)}
          </span>
        );
      },
    },
    {
      title: t('text.trading.price'),
      dataIndex: 'price',
      key: 'price',
      width: 110,
      render: (v: string) => trim(v, 4),
    },
    {
      title: t('text.strategy.positionAfter'),
      dataIndex: 'positionAfter',
      key: 'positionAfter',
      width: 130,
      render: (v: string) => trim(v, 8),
    },
    {
      title: t('text.strategy.targetEquity'),
      dataIndex: 'equityAfter',
      key: 'equityAfter',
      width: 130,
      render: (v: string) => num(v, 2),
    },
  ];

  return (
    <Table
      dataSource={records || []}
      columns={columns}
      rowKey={(_, index) => String(index)}
      size="small"
      pagination={{ pageSize: 10, showTotal: (total) => t('text.strategy.targetTotalRecords', { total }) }}
      scroll={{ x: 920 }}
    />
  );
};

const DataWarnings = ({ priceSource, filledBars }: { priceSource?: string | null; filledBars?: number | null }) => {
  const { t } = useTranslation();
  return (
    <>
      {priceSource === 'SPOT_FALLBACK' && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 16 }}
          message={t('text.strategy.backtestSpotFallback')}
        />
      )}
      {(filledBars ?? 0) > 0 && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 16 }}
          message={t('text.strategy.filledBarsTip', { count: filledBars ?? 0 })}
        />
      )}
    </>
  );
};

const EquityCard = ({
  result,
}: {
  result: Pick<TargetBacktestResultVO, 'startTime' | 'endTime' | 'initialCapital' | 'finalCapital' | 'totalProfit'
    | 'totalFee' | 'totalFunding' | 'dailyEquity'>;
}) => {
  const { t } = useTranslation();
  return (
    <Card
      title={t('text.strategy.equityCurve')}
      size="small"
      style={{ marginBottom: 20 }}
      extra={
        <Space size="small" style={{ fontSize: 12, color: '#999' }} wrap>
          <span>
            {t('text.strategy.backtestTimeRange')}: {formatTimestamp(result.startTime, 'YYYY-MM-DD HH:mm')} ~{' '}
            {formatTimestamp(result.endTime, 'YYYY-MM-DD HH:mm')}
          </span>
          <Divider type="vertical" />
          <span>{t('text.strategy.initialCapital')}: {num(result.initialCapital, 2)}</span>
          <Divider type="vertical" />
          <span>{t('text.strategy.endingCapital')}: {num(result.finalCapital, 2)}</span>
          <Divider type="vertical" />
          <span>{t('text.strategy.totalFee')}: {num(result.totalFee, 2)}</span>
          <Divider type="vertical" />
          <span>{t('text.strategy.totalFunding')}: {num(result.totalFunding, 2)}</span>
          <Divider type="vertical" />
          <span style={{ color: profitColor(result.totalProfit), fontWeight: 600 }}>
            {t('text.strategy.totalProfit')}: {Number(result.totalProfit) >= 0 ? '+' : ''}{num(result.totalProfit, 2)}
          </span>
        </Space>
      }
    >
      <EquityChart data={result.dailyEquity || []} emptyText={t('text.strategy.equityNotEnough')} />
    </Card>
  );
};

/** 慢腿（4h 趋势分档）回测结果 */
export const TargetBacktestResultView = ({ result }: { result: TargetBacktestResultVO }) => {
  const { t } = useTranslation();
  return (
    <>
      <DataWarnings priceSource={result.priceSource} filledBars={result.filledBars} />
      <Row gutter={[12, 12]} style={{ marginBottom: 20 }}>
        <StatCard
          title={t('text.strategy.returnRate')}
          value={num(result.returnRate, 2)}
          suffix="%"
          color={profitColor(result.returnRate)}
        />
        <StatCard
          title={t('text.strategy.annualizedReturn')}
          value={num(result.annualizedReturn, 2)}
          suffix="%"
          color={profitColor(result.annualizedReturn)}
        />
        <StatCard title={t('text.strategy.maxDrawdown')} value={num(result.maxDrawdown, 2)} suffix="%" color="#ff4d4f" />
        <StatCard
          title={t('text.strategy.totalProfit')}
          value={num(result.totalProfit, 2)}
          color={profitColor(result.totalProfit)}
        />
        <StatCard title={t('text.strategy.endingCapital')} value={num(result.finalCapital, 2)} />
        <StatCard title={t('text.strategy.rebalanceCount')} value={result.rebalanceCount} precision={0} />
        <StatCard title={t('text.strategy.stopLossCount')} value={result.stopLossCount} precision={0} />
        <StatCard title={t('text.strategy.totalFee')} value={num(result.totalFee, 2)} />
        <StatCard title={t('text.strategy.totalFunding')} value={num(result.totalFunding, 2)} />
      </Row>
      <EquityCard result={result} />
      <Card title={t('text.strategy.rebalanceDetails')} size="small">
        <RebalanceResultTable records={result.rebalances || []} />
      </Card>
    </>
  );
};

/** 快慢两腿合并回测结果：另分列快腿、慢腿盈亏 */
export const CombinedBacktestResultView = ({ result }: { result: CombinedBacktestResultVO }) => {
  const { t } = useTranslation();
  return (
    <>
      <DataWarnings priceSource={result.priceSource} filledBars={result.filledBars} />
      <Row gutter={[12, 12]} style={{ marginBottom: 20 }}>
        <StatCard
          title={t('text.strategy.returnRate')}
          value={num(result.returnRate, 2)}
          suffix="%"
          color={profitColor(result.returnRate)}
        />
        <StatCard
          title={t('text.strategy.annualizedReturn')}
          value={num(result.annualizedReturn, 2)}
          suffix="%"
          color={profitColor(result.annualizedReturn)}
        />
        <StatCard title={t('text.strategy.maxDrawdown')} value={num(result.maxDrawdown, 2)} suffix="%" color="#ff4d4f" />
        <StatCard
          title={t('text.strategy.totalProfit')}
          value={num(result.totalProfit, 2)}
          color={profitColor(result.totalProfit)}
        />
        <StatCard title={t('text.strategy.endingCapital')} value={num(result.finalCapital, 2)} />
        <StatCard title={t('text.strategy.totalFee')} value={num(result.totalFee, 2)} />
        <StatCard title={t('text.strategy.totalFunding')} value={num(result.totalFunding, 2)} />
        <StatCard
          title={t('text.strategy.fastProfit')}
          value={num(result.fastProfit, 2)}
          color={profitColor(result.fastProfit)}
        />
        <StatCard
          title={t('text.strategy.slowProfit')}
          value={num(result.slowProfit, 2)}
          color={profitColor(result.slowProfit)}
        />
        <StatCard title={t('text.strategy.fastTradeCount')} value={result.fastTradeCount} precision={0} />
        <StatCard title={t('text.strategy.slowRebalanceCount')} value={result.slowRebalanceCount} precision={0} />
        <StatCard title={t('text.strategy.slowStopLossCount')} value={result.slowStopLossCount} precision={0} />
      </Row>
      <EquityCard result={result} />
      <Card title={t('text.strategy.rebalanceDetails')} size="small">
        <RebalanceResultTable records={result.slowRebalances || []} />
      </Card>
    </>
  );
};
