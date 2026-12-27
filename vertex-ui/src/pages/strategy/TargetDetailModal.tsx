import { useEffect, useState } from 'react';
import {
  Alert, Button, Card, Col, Descriptions, Empty, Modal, Row, Space, Spin, Statistic, Table, Tag,
} from 'antd';
import { useTranslation } from 'react-i18next';
import {
  strategyApi,
  type StrategyVO,
  type TargetRebalanceVO,
  type TargetStateVO,
} from '../../api/strategy';
import { positionApi, type PositionVO } from '../../api/trading';
import { formatServerTime, formatTimestamp } from '../../utils/date';

interface TargetDetailModalProps {
  strategy: StrategyVO;
  visible: boolean;
  onClose: () => void;
}

interface LoadState<T> {
  loading: boolean;
  error: string | null;
  data: T;
}

function errorText(err: unknown, fallback: string): string {
  return err instanceof Error && err.message ? err.message : fallback;
}

function trimNum(value: string | number | null | undefined, digits = 4): string {
  if (value === null || value === undefined || value === '') return '-';
  const n = Number(value);
  return Number.isFinite(n) ? Number(n.toFixed(digits)).toString() : String(value);
}

function signedNum(value: string | number | null | undefined, digits = 8): string {
  if (value === null || value === undefined || value === '') return '-';
  const n = Number(value);
  if (!Number.isFinite(n)) return String(value);
  const text = Number(Math.abs(n).toFixed(digits)).toString();
  return n > 0 ? `+${text}` : n < 0 ? `-${text}` : '0';
}

/**
 * 4h 趋势分档策略的「档位」详情弹窗：
 * 当前档位 / 止损锁定状态、当前持仓（复用现有持仓接口）、调仓记录（分页）。
 * 每一块都区分“加载中”“加载失败”“成功但为空”，加载失败不会显示成空仓或 0 档。
 */
export const TargetDetailModal = ({ strategy, visible, onClose }: TargetDetailModalProps) => {
  const { t } = useTranslation();
  const [stateReload, setStateReload] = useState(0);
  const [positionReload, setPositionReload] = useState(0);
  const [rebalanceReload, setRebalanceReload] = useState(0);
  const [pageNum, setPageNum] = useState(1);
  const pageSize = 10;

  const [stateData, setStateData] = useState<LoadState<TargetStateVO | null>>({
    loading: true, error: null, data: null,
  });
  const [positionData, setPositionData] = useState<LoadState<PositionVO | null>>({
    loading: true, error: null, data: null,
  });
  const [rebalanceData, setRebalanceData] = useState<{
    loading: boolean;
    error: string | null;
    records: TargetRebalanceVO[];
    total: number;
  }>({ loading: true, error: null, records: [], total: 0 });

  useEffect(() => {
    if (!visible) return;
    let cancelled = false;
    strategyApi.targetState(strategy.id)
      .then((res) => {
        if (cancelled) return;
        setStateData({ loading: false, error: null, data: res.data ?? null });
      })
      .catch((err) => {
        if (cancelled) return;
        setStateData({ loading: false, error: errorText(err, t('text.strategy.targetLoadFailed')), data: null });
      });
    return () => { cancelled = true; };
  }, [visible, strategy.id, stateReload, t]);

  useEffect(() => {
    if (!visible) return;
    let cancelled = false;
    positionApi.page({ strategyId: strategy.id, status: 'OPEN', pageNum: 1, pageSize: 10 })
      .then((res) => {
        if (cancelled) return;
        const records = res.data?.records ?? [];
        const open = records.find((p) => p.status === 'OPEN') ?? null;
        setPositionData({ loading: false, error: null, data: open });
      })
      .catch((err) => {
        if (cancelled) return;
        setPositionData({ loading: false, error: errorText(err, t('text.strategy.targetLoadFailed')), data: null });
      });
    return () => { cancelled = true; };
  }, [visible, strategy.id, positionReload, t]);

  useEffect(() => {
    if (!visible) return;
    let cancelled = false;
    strategyApi.targetRebalances(strategy.id, { pageNum, pageSize })
      .then((res) => {
        if (cancelled) return;
        setRebalanceData({
          loading: false,
          error: null,
          records: res.data?.records ?? [],
          total: res.data?.total ?? 0,
        });
      })
      .catch((err) => {
        if (cancelled) return;
        setRebalanceData({
          loading: false,
          error: errorText(err, t('text.strategy.targetLoadFailed')),
          records: [],
          total: 0,
        });
      });
    return () => { cancelled = true; };
  }, [visible, strategy.id, pageNum, pageSize, rebalanceReload, t]);

  const errorAlert = (message: string, reload: () => void) => (
    <Alert
      type="error"
      showIcon
      message={t('text.strategy.targetLoadFailed')}
      description={message}
      action={
        <Button size="small" onClick={reload}>
          {t('text.strategy.targetRetry')}
        </Button>
      }
    />
  );

  const renderState = () => {
    if (stateData.loading) {
      return <Spin />;
    }
    if (stateData.error) {
      return errorAlert(stateData.error, () => {
        setStateData({ loading: true, error: null, data: null });
        setStateReload((n) => n + 1);
      });
    }
    const state = stateData.data;
    if (!state || !state.processed) {
      return (
        <Alert
          type="info"
          showIcon
          message={state?.message || t('text.strategy.targetNotProcessed')}
          description={t('text.strategy.targetNotProcessedDesc')}
        />
      );
    }
    return (
      <>
      <Row gutter={[16, 16]}>
        <Col xs={12} md={6}>
          <Card size="small">
            <Statistic title={t('text.strategy.targetCurrentLevel')} value={state.executedLevel ?? '-'} precision={0} />
          </Card>
        </Col>
        <Col xs={12} md={6}>
          <Card size="small">
            <div style={{ color: 'rgba(0,0,0,0.45)', fontSize: 14, marginBottom: 8 }}>
              {t('text.strategy.targetLockStatus')}
            </div>
            {state.stopLocked ? (
              <Space direction="vertical" size={2}>
                <Tag color="orange">{t('text.strategy.targetLocked')}</Tag>
                <span style={{ color: '#999', fontSize: 12 }}>{t('text.strategy.targetLockedTip')}</span>
              </Space>
            ) : (
              <Tag color="green">{t('text.strategy.targetUnlocked')}</Tag>
            )}
          </Card>
        </Col>
        <Col xs={12} md={6}>
          <Card size="small">
            <div style={{ color: 'rgba(0,0,0,0.45)', fontSize: 14, marginBottom: 8 }}>
              {t('text.strategy.targetLastBarTime')}
            </div>
            <div>{formatTimestamp(state.lastBarTime, 'YYYY-MM-DD HH:mm')}</div>
          </Card>
        </Col>
        <Col xs={12} md={6}>
          <Card size="small">
            <div style={{ color: 'rgba(0,0,0,0.45)', fontSize: 14, marginBottom: 8 }}>
              {t('text.strategy.targetUpdatedAt')}
            </div>
            <div>{formatServerTime(state.updateTime)}</div>
          </Card>
        </Col>
      </Row>
      {state.pendingOrderId ? (
        <Alert
          type="warning"
          showIcon
          style={{ marginTop: 12 }}
          message={t('text.strategy.targetPendingOrder')}
          description={t('text.strategy.targetPendingOrderDesc', { orderId: state.pendingOrderId })}
        />
      ) : null}
      </>
    );
  };

  const renderPosition = () => {
    if (positionData.loading) {
      return <Spin />;
    }
    if (positionData.error) {
      return errorAlert(positionData.error, () => {
        setPositionData({ loading: true, error: null, data: null });
        setPositionReload((n) => n + 1);
      });
    }
    const position = positionData.data;
    if (!position) {
      return <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('text.strategy.targetNoPosition')} />;
    }
    const pnl = Number(position.unrealizedPnl);
    const pnlColor = !Number.isFinite(pnl) || pnl === 0 ? undefined : pnl > 0 ? '#52c41a' : '#ff4d4f';
    return (
      <Descriptions size="small" bordered column={{ xs: 1, sm: 2, md: 3 }}>
        <Descriptions.Item label={t('text.trading.positionSide')}>
          <Tag color={position.side === 'LONG' ? 'green' : 'blue'}>
            {position.side === 'LONG' ? t('text.trading.long') : t('text.trading.short')}
          </Tag>
        </Descriptions.Item>
        <Descriptions.Item label={t('text.trading.quantity')}>
          {trimNum(position.quantity, 8)}
        </Descriptions.Item>
        <Descriptions.Item label={t('text.strategy.targetAvgPrice')}>
          {trimNum(position.entryPrice, 4)}
        </Descriptions.Item>
        <Descriptions.Item label={t('text.trading.currentPrice')}>
          {trimNum(position.currentPrice, 4)}
        </Descriptions.Item>
        <Descriptions.Item label={t('text.strategy.targetStopPrice')}>
          {position.stopLoss == null ? '-' : trimNum(position.stopLoss, 4)}
        </Descriptions.Item>
        <Descriptions.Item label={t('text.trading.unrealizedPnl')}>
          <span style={{ color: pnlColor, fontWeight: 600 }}>
            {Number.isFinite(pnl)
              ? `${pnl > 0 ? '+' : ''}${pnl.toFixed(2)}`
              : '-'}
          </span>
        </Descriptions.Item>
      </Descriptions>
    );
  };

  const rebalanceColumns = [
    {
      title: t('text.strategy.targetBarTime'),
      dataIndex: 'barTime',
      key: 'barTime',
      width: 160,
      render: (v: number) => formatTimestamp(v, 'YYYY-MM-DD HH:mm'),
    },
    { title: t('text.strategy.targetFromLevel'), dataIndex: 'fromLevel', key: 'fromLevel', width: 100 },
    { title: t('text.strategy.targetTargetLevel'), dataIndex: 'targetLevel', key: 'targetLevel', width: 90 },
    { title: t('text.strategy.targetToLevel'), dataIndex: 'toLevel', key: 'toLevel', width: 100 },
    {
      title: t('text.strategy.targetStatus'),
      dataIndex: 'status',
      key: 'status',
      width: 100,
      render: (v: string) => {
        const color = v === 'SUCCESS' ? 'green' : v === 'PARTIAL' ? 'blue' : v === 'SKIPPED' ? 'orange' : 'red';
        return <Tag color={color}>{v}</Tag>;
      },
    },
    {
      title: t('text.trading.quantity'),
      dataIndex: 'quantity',
      key: 'quantity',
      width: 120,
      render: (v: string | number) => {
        const n = Number(v);
        return (
          <span style={{ color: n > 0 ? '#52c41a' : n < 0 ? '#ff4d4f' : undefined, fontWeight: 600 }}>
            {signedNum(v, 8)}
          </span>
        );
      },
    },
    {
      title: t('text.trading.price'),
      dataIndex: 'price',
      key: 'price',
      width: 110,
      render: (v: string | number | null) => trimNum(v, 4),
    },
    {
      title: t('text.strategy.targetEquity'),
      dataIndex: 'equity',
      key: 'equity',
      width: 120,
      render: (v: string | number | null) => (v == null ? '-' : trimNum(v, 2)),
    },
    {
      title: t('text.strategy.targetMessage'),
      dataIndex: 'message',
      key: 'message',
      render: (v: string | null) => v || '-',
    },
  ];

  return (
    <Modal
      title={t('text.strategy.targetDetailTitle', { name: strategy.name })}
      open={visible}
      onCancel={onClose}
      footer={null}
      width={1040}
      destroyOnHidden
    >
      <Card title={t('text.strategy.targetLevelTitle')} size="small" style={{ marginBottom: 16 }}>
        {renderState()}
      </Card>
      <Card title={t('text.strategy.targetCurrentPosition')} size="small" style={{ marginBottom: 16 }}>
        {renderPosition()}
      </Card>
      <Card title={t('text.strategy.targetRebalanceHistory')} size="small">
        {rebalanceData.error ? (
          errorAlert(rebalanceData.error, () => {
            setRebalanceData((prev) => ({ ...prev, loading: true, error: null }));
            setRebalanceReload((n) => n + 1);
          })
        ) : (
          <Table
            dataSource={rebalanceData.records}
            columns={rebalanceColumns}
            rowKey="id"
            size="small"
            loading={rebalanceData.loading}
            locale={{ emptyText: rebalanceData.loading ? ' ' : t('text.strategy.targetNoRecords') }}
            pagination={{
              current: pageNum,
              pageSize,
              total: rebalanceData.total,
              showSizeChanger: false,
              onChange: (p) => {
                setRebalanceData((prev) => ({ ...prev, loading: true, error: null }));
                setPageNum(p);
              },
              showTotal: (total) => t('text.strategy.targetTotalRecords', { total }),
            }}
            scroll={{ x: 900 }}
          />
        )}
      </Card>
    </Modal>
  );
};
