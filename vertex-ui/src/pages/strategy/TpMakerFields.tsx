import { Alert, Form, InputNumber, Space, Switch } from 'antd';
import type { FormInstance } from 'antd';
import { useTranslation } from 'react-i18next';
import type { ExchangeAccountVO } from '../../api/trading';
import { tpMakerBlockReason, type TpMakerStatus } from './tpMaker';

/** 不能打开时显示为关闭并置灰，但不改表单里的值；提交时另行处理 */
const GatedSwitch = ({ blocked, checked, onChange }: {
  blocked: boolean;
  checked?: boolean;
  onChange?: (v: boolean) => void;
}) => <Switch checked={!blocked && !!checked} disabled={blocked} onChange={onChange} />;

export const TpMakerFields = ({ form, accounts, status }: {
  form: FormInstance;
  accounts: ExchangeAccountVO[];
  status: TpMakerStatus;
}) => {
  const { t } = useTranslation();
  const values = {
    executionMode: Form.useWatch('executionMode', form),
    accountId: Form.useWatch('accountId', form),
    takeProfitPct: Form.useWatch('takeProfitPct', form),
    atrTakeProfitMultiplier: Form.useWatch('atrTakeProfitMultiplier', form),
    takeProfitSize1: Form.useWatch('takeProfitSize1', form),
  };
  const reason = tpMakerBlockReason(values, accounts, status);

  return (
    <div style={{ marginBottom: 16 }}>
      <Space size="large" wrap align="start">
        <Form.Item
          name="tpMakerEnabled"
          valuePropName="checked"
          label={t('text.strategy.tpMaker')}
          tooltip={t('text.strategy.tpMakerTip')}
          extra={reason ? <div style={{ maxWidth: 320 }}>{t(reason)}</div> : undefined}
        >
          <GatedSwitch blocked={!!reason} />
        </Form.Item>
        <Form.Item name="tpMakerFeeRate" label={t('text.strategy.makerFeeRate')}>
          <InputNumber min={0} max={0.01} step={0.0001} style={{ width: 160 }} placeholder="0.0002" disabled={!!reason} />
        </Form.Item>
      </Space>
      <Alert
        type={status?.liveEnabled ? 'info' : 'warning'}
        showIcon
        message={t(status === null
          ? 'text.strategy.tpMakerGateUnknown'
          : status.liveEnabled ? 'text.strategy.tpMakerGateOpen' : 'text.strategy.tpMakerGateClosed')}
        description={t('text.strategy.tpMakerNewPositionsOnly')}
      />
    </div>
  );
};
