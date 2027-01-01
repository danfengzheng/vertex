import { useEffect, useState } from 'react';
import { Alert, Button, Card, Input, InputNumber, Modal, Space, Spin, Switch, Table, Tag, message } from 'antd';
import { ReloadOutlined, SaveOutlined, SendOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { tradingConfigApi } from '../../api/tradingConfig';
import type { TradingConfigChange, TradingConfigItem, TradingConfigVO } from '../../api/tradingConfig';
import { formatServerTime } from '../../utils/date';

const TP_MAKER = 'trading.tp-maker-live-enabled';
const TARGET = 'trading.target-live-enabled';
const REALTIME = 'trading.realtime-stop-enabled';
const BOT_TOKEN = 'telegram.bot-token';

/** 配置键 → i18n 名称（键里有点号，不能直接做 i18n 路径） */
const SLUG: Record<string, string> = {
  [TP_MAKER]: 'tpMaker',
  [TARGET]: 'target',
  [REALTIME]: 'realtime',
  'trading.realtime-tp-max-pullback-pct': 'pullback',
  'trading.slippage.max-slippage-pct': 'maxSlippage',
  'trading.slippage.limit-price-pct': 'limitPrice',
  'strategy.min-eval-interval-ms': 'minEval',
  [BOT_TOKEN]: 'botToken',
  'telegram.chat-id': 'chatId',
};

const GROUPS = [
  { title: 'groupLive', keys: [TP_MAKER, TARGET] },
  {
    title: 'groupRisk',
    keys: [
      REALTIME,
      'trading.realtime-tp-max-pullback-pct',
      'trading.slippage.max-slippage-pct',
      'trading.slippage.limit-price-pct',
      'strategy.min-eval-interval-ms',
    ],
  },
  { title: 'groupTelegram', keys: [BOT_TOKEN, 'telegram.chat-id'] },
];

/** 交易设置：保存后几秒内生效 */
export const TradingConfig = () => {
  const { t } = useTranslation();
  const [data, setData] = useState<TradingConfigVO | null>(null);
  /** 用户改过但还没保存的值；保存失败时保留 */
  const [draft, setDraft] = useState<Record<string, string>>({});
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [testing, setTesting] = useState(false);
  const [modal, modalHolder] = Modal.useModal();

  const load = async () => {
    setLoading(true);
    try {
      setData((await tradingConfigApi.get()).data);
    } catch {
      // 请求层已提示
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    load();
  }, []);

  const tc = (key: string, options?: Record<string, unknown>) =>
    String(t(`text.tradingConfig.${key}`, options as never));

  const show = (key: string, value: string | null) => {
    if (value === 'true') return tc('on');
    if (value === 'false') return tc('off');
    if (value !== null) return value;
    return key === BOT_TOKEN || key === 'telegram.chat-id' ? tc('fromYaml') : tc('unknown');
  };

  const item = (key: string) => data?.items.find((i) => i.key === key);

  const setValue = (target: TradingConfigItem, value: string | null) => {
    setDraft((old) => {
      const next = { ...old };
      // 清空输入框时保留空字符串，避免立刻跳回原值；保存时忽略空项
      if (value === null || (target.type !== 'SECRET' && value === target.value)) {
        delete next[target.key];
      } else {
        next[target.key] = value;
      }
      return next;
    });
  };

  /** 需要弹窗说明后果的变化 */
  const warnings = async (changes: TradingConfigChange[]) => {
    const list: string[] = [];
    let confirm = false;
    for (const change of changes) {
      const current = item(change.key);
      if (!current) continue;
      const after = change.reset ? current.defaultValue : change.value;
      if ((change.key === TP_MAKER || change.key === TARGET) && current.value !== 'true' && after !== 'false') {
        list.push(tc(change.key === TP_MAKER ? 'warnTpMaker' : 'warnTarget'));
        confirm = true;
      }
      if (change.key === REALTIME && current.value !== 'false' && after !== 'true') {
        list.push(tc('warnRealtimeOff'));
        confirm = true;
      }
      if (change.key === TARGET && current.value === 'true' && after === 'false') {
        // 弹窗时重新取一次持仓数；取不到就明说，不能显示 0
        let count: number | null = null;
        try {
          count = (await tradingConfigApi.get()).data.targetLivePositions;
        } catch {
          count = null;
        }
        list.push(tc('warnTargetOff', { count: count === null ? tc('countUnknown') : count }));
      }
    }
    return { list, confirm };
  };

  const submit = async (changes: TradingConfigChange[]) => {
    setSaving(true);
    try {
      const { list, confirm } = await warnings(changes);
      if (list.length > 0) {
        const ok = await modal.confirm({
          title: tc('confirmTitle'),
          content: list.map((text) => <p key={text}>{text}</p>),
          okText: tc('confirmOk'),
          cancelText: tc('confirmCancel'),
          okButtonProps: { danger: true },
        });
        if (!ok) return;
      }
      const res = await tradingConfigApi.save(changes, confirm);
      setData(res.data);
      setDraft((old) => {
        const next = { ...old };
        changes.forEach((c) => delete next[c.key]);
        return next;
      });
      message.success(tc('saved'));
    } catch {
      // 请求层已提示；保留用户输入
    } finally {
      setSaving(false);
    }
  };

  const save = () =>
    submit(Object.entries(draft)
      .filter(([, value]) => value !== '')
      .map(([key, value]) => ({ key, value, version: item(key)!.version })));

  const reset = (target: TradingConfigItem) =>
    submit([{ key: target.key, reset: true, version: target.version }]);

  const sendTest = async () => {
    setTesting(true);
    try {
      const res = (await tradingConfigApi.testTelegram()).data;
      if (res.success) message.success(res.message);
      else message.error(res.message);
    } catch {
      // 请求层已提示
    } finally {
      setTesting(false);
    }
  };

  const control = (target: TradingConfigItem) => {
    const value = draft[target.key];
    const disabled = !data?.tableReady || saving;
    const label = tc(`items.${SLUG[target.key]}.name`);
    if (target.type === 'BOOLEAN') {
      return (
        <Switch
          aria-label={label}
          disabled={disabled}
          checked={(value ?? target.value) === 'true'}
          onChange={(checked) => setValue(target, String(checked))}
        />
      );
    }
    if (target.type === 'SECRET') {
      return (
        <Input.Password
          aria-label={label}
          disabled={disabled}
          style={{ width: 360 }}
          autoComplete="new-password"
          placeholder={tc('keepBlank')}
          value={value ?? ''}
          onChange={(e) => setValue(target, e.target.value)}
        />
      );
    }
    if (target.type === 'TEXT') {
      return (
        <Input
          aria-label={label}
          disabled={disabled}
          style={{ width: 360 }}
          value={value ?? target.value ?? ''}
          onChange={(e) => setValue(target, e.target.value)}
        />
      );
    }
    // 不设 min/max：超出范围时由后端拒绝，避免输入框悄悄改掉用户的值
    return (
      <InputNumber<string>
        aria-label={label}
        disabled={disabled}
        style={{ width: 160 }}
        stringMode
        value={(value ?? target.value) || null}
        onChange={(v) => setValue(target, v === null ? '' : String(v))}
      />
    );
  };

  const row = (key: string) => {
    const target = item(key);
    if (!target) return null;
    return (
      <div key={key} data-config-key={key} style={{
        display: 'flex', gap: 16, alignItems: 'center', justifyContent: 'space-between',
        flexWrap: 'wrap', padding: '12px 0', borderBottom: '1px solid #f0f0f0',
      }}>
        <div style={{ flex: '1 1 360px' }}>
          <Space>
            <strong>{tc(`items.${SLUG[key]}.name`)}</strong>
            <Tag color={target.modified ? 'blue' : 'default'}>
              {tc(target.modified ? 'sourceModified' : 'sourceDefault')}
            </Tag>
          </Space>
          <div style={{ color: '#888' }}>{tc(`items.${SLUG[key]}.desc`)}</div>
          <div style={{ color: '#888', fontSize: 12 }}>
            {tc('current')}：
            {target.type === 'SECRET' && target.modified && target.secretTail
              ? tc('secretSet', { tail: target.secretTail })
              : show(key, target.value)}
            {target.defaultValue !== null && <>{' · '}{tc('defaultValue')}：{show(key, target.defaultValue)}</>}
            {target.min !== null && <>{' · '}{tc('range')}：{target.min}～{target.max}</>}
          </div>
          {target.broken && <div style={{ color: '#cf1322', fontSize: 12 }}>{tc('broken')}</div>}
        </div>
        <Space>
          {control(target)}
          <Button size="small" disabled={!target.modified || saving} onClick={() => reset(target)}>
            {tc('reset')}
          </Button>
        </Space>
      </div>
    );
  };

  const count = Object.values(draft).filter((v) => v !== '').length;
  const historyValue = (value: string | null) => {
    if (value === null) return tc('historyDefault');
    if (value === 'true') return tc('on');
    if (value === 'false') return tc('off');
    return value;
  };

  return (
    <div>
      {modalHolder}
      <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <div>
          <h2 style={{ margin: 0, fontSize: 20, fontWeight: 600 }}>{tc('title')}</h2>
          <span style={{ color: '#888' }}>{tc('hint')}</span>
        </div>
        <Space>
          {count > 0 && <span>{tc('pending', { count })}</span>}
          <Button icon={<ReloadOutlined />} onClick={load} loading={loading}>{tc('refresh')}</Button>
          <Button disabled={Object.keys(draft).length === 0 || saving} onClick={() => setDraft({})}>{tc('discard')}</Button>
          <Button type="primary" icon={<SaveOutlined />} disabled={count === 0} loading={saving} onClick={save}>
            {tc('save')}
          </Button>
        </Space>
      </div>

      {data && !data.tableReady && (
        <Alert type="warning" showIcon title={tc('tableMissing')} style={{ marginBottom: 16 }} />
      )}

      <Spin spinning={loading}>
        <Space orientation="vertical" size={16} style={{ width: '100%' }}>
          {GROUPS.map((group) => (
            <Card
              key={group.title}
              title={tc(group.title)}
              extra={group.title === 'groupTelegram' && (
                <Button icon={<SendOutlined />} loading={testing} title={tc('testHint')} onClick={sendTest}>
                  {tc('test')}
                </Button>
              )}
            >
              {group.keys.map(row)}
            </Card>
          ))}
          <Card title={tc('history')}>
            <Table
              size="small"
              pagination={{ pageSize: 10, hideOnSinglePage: true }}
              rowKey={(r) => `${r.key}-${r.updateTime}-${r.newValue}`}
              dataSource={data?.history ?? []}
              columns={[
                { title: tc('historyKey'), dataIndex: 'key', render: (k: string) => (SLUG[k] ? tc(`items.${SLUG[k]}.name`) : k) },
                { title: tc('historyOld'), dataIndex: 'oldValue', render: historyValue },
                { title: tc('historyNew'), dataIndex: 'newValue', render: historyValue },
                { title: tc('historyBy'), dataIndex: 'updateBy' },
                { title: tc('historyTime'), dataIndex: 'updateTime', render: (v: string) => formatServerTime(v) },
              ]}
            />
          </Card>
        </Space>
      </Spin>
    </div>
  );
};
