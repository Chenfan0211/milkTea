<script setup lang="ts">
defineOptions({
  name: 'FinanceReconcile'
});

import AdminListPage from '@/views/_shared/AdminListPage.vue';
import type { AdminListConfig, SearchField, RowAction } from '@/views/_shared/types';
import type { DataTableColumns } from 'naive-ui';
import { useAdminStore } from '@/store/modules/admin';
import { renderTag, statusMap, renderMoney, renderDateTime } from '@/views/_shared/render';
import { request } from '@/service/request';

const store = useAdminStore();
const base = '/api/v1/admin/finance/reconcile';
async function post(path: string, params?: Record<string, any>) {
  const { error } = await request({ url: `${base}${path}`, method: 'post', params });
  if (error) throw error;
}
async function funds(path: string, page: number, pageSize: number) {
  const { data, error } = await request<{ records: Record<string, any>[]; total: number }>({
    url: `${base}${path}`,
    params: { current: page, size: pageSize }
  });
  if (error) throw error;
  const rows = (data?.records ?? []).map(row =>
    Object.fromEntries(
      Object.entries(row).map(([key, value]) => [key.replace(/_([a-z])/g, (_, c: string) => c.toUpperCase()), value])
    )
  );
  return { data: rows, total: data?.total ?? 0 };
}

const columns: DataTableColumns<any> = [
  {
    title: '异常类型',
    key: 'issueType',
    width: 120,
    render: renderTag(
      'issueType',
      statusMap({
        MISSING_SPLIT: ['缺失分账快照', 'info'],
        MISSING_REVERSE: ['退款未冲正', 'warning'],
        SPLIT_AMOUNT_MISMATCH: ['分账金额不一致', 'error'],
        FUND_RECEIVABLE: ['待追偿', 'error'],
        FUND_RETURN_REVIEW: ['渠道归还待复核', 'error'],
        FUND_REQUEST_UNKNOWN: ['渠道请求待核证', 'warning'],
        FUND_FEE_MISMATCH: ['手续费差异', 'warning'],
        FUND_FEE_BUDGET_EXCEEDED: ['手续费超核证上限', 'error'],
        FUND_SOURCE_MISMATCH: ['资金来源不匹配', 'error'],
        STORED_VALUE_UNFUNDED: ['储值资金未落实', 'error'],
        PAYOUT_MISMATCH: ['出款金额或凭证差异', 'error'],
        FUND_PENDING_CREDIT: ['分红待入账', 'warning'],
        FUND_REFUND_PENDING: ['退款待冲正', 'warning'],
        FUND_SPLIT_PENDING: ['原分账事件待恢复', 'warning'],
        FUND_BALANCE_PAY_REVIEW: ['储值支付待核证', 'error'],
        FUND_REFUND_CHANNEL_UNKNOWN: ['原退款渠道待核证', 'error'],
        FUND_REFUND_LEGACY_REVIEW: ['历史退款冲正待核证', 'warning'],
        FUND_PURCHASE_UNVERIFIED: ['开通费待核证', 'warning']
      })
    )
  },
  { title: '业务编号', key: 'orderNo', width: 190 },
  { title: '系统值', key: 'systemValue', width: 110 },
  { title: '三方值', key: 'thirdValue', width: 110 },
  { title: '差异金额(元)', key: 'diffAmount', width: 120, align: 'right' as const, render: renderMoney('diffAmount') },
  { title: '发现时间', key: 'foundTime', width: 170, render: renderDateTime('foundTime') },
  {
    title: '处理状态',
    key: 'status',
    width: 110,
    render: renderTag(
      'status',
      statusMap({ OPEN: ['待处理', 'warning'], RESOLVED: ['已处理', 'success'], IGNORED: ['已忽略', 'default'] })
    )
  }
];
const searchFields: SearchField[] = [
  { key: 'orderNo', label: '订单号', placeholder: '订单号' },
  {
    key: 'status',
    label: '状态',
    type: 'select',
    options: [
      { label: '待处理', value: 'OPEN' },
      { label: '已处理', value: 'RESOLVED' }
    ]
  }
];
const toolbar: RowAction[] = [
  {
    label: '重新对账',
    type: 'primary',
    confirm: '确认执行资金对账？',
    handler: async () => {
      await post('/run');
      window.$message?.success('本轮对账已完成');
    }
  }
];
const rowActions: RowAction[] = [
  {
    label: '原号核查',
    type: 'info',
    reasonPrompt: '请填写核查原因',
    visible: row =>
      row.status === 'OPEN' &&
      (['FUND_REQUEST_UNKNOWN', 'FUND_FEE_MISMATCH'].includes(row.issueType) ||
        String(row.fundingKey ?? '').startsWith('PAYOUT_MISMATCH:PAYOUT_REVIEW:')),
    handler: async (row, reason) => {
      await post(`/issues/${row.id}/recheck`, { reason });
      window.$message?.success('已登记原请求核查任务');
    }
  },
  {
    label: '标记处理',
    type: 'success',
    modal: 'edit',
    visible: row => row.status === 'OPEN'
  }
];
const config: AdminListConfig = {
  title: '对账异常池',
  remoteKey: 'reconciles',
  columns,
  searchFields,
  toolbar,
  rowActions,
  form: {
    title: '核证处理异常',
    fields: [
      { key: 'proofNo', label: '处理凭证号', maxlength: 128 },
      { key: 'reason', label: '处理原因', type: 'textarea', maxlength: 255 }
    ],
    toFormData: () => ({ proofNo: '', reason: '' }),
    onSubmit: async (data, row) =>
      post(`/issues/${row.id}/resolve`, { status: 'RESOLVED', proofNo: data.proofNo, reason: data.reason })
  },
  loadData: async ({ page, pageSize, search }) => store.queryRemote('reconciles', search, page, pageSize)
};

const recoveryConfig: AdminListConfig = {
  title: '待追偿资金',
  columns: [
    { title: '追偿编号', key: 'recoveryNo', minWidth: 220 },
    { title: '业务号', key: 'bizNo', minWidth: 160 },
    { title: '主体', key: 'subjectId', width: 100 },
    { title: '渠道', key: 'channel', width: 100 },
    { title: '目标(元)', key: 'targetAmount', render: renderMoney('targetAmount') },
    { title: '账内实扣(元)', key: 'localRecoveredAmount', render: renderMoney('localRecoveredAmount') },
    { title: '历史渠道归还(元)', key: 'channelReturnedAmount', render: renderMoney('channelReturnedAmount') },
    { title: '归还待核证(元)', key: 'channelReviewAmount', render: renderMoney('channelReviewAmount') },
    { title: '待追偿(元)', key: 'receivableAmount', render: renderMoney('receivableAmount') }
  ],
  rowActions: [{ label: '核证追偿', type: 'primary', modal: 'edit', visible: row => Number(row.receivableAmount) > 0 }],
  form: {
    title: '核证实际追偿',
    fields: [
      { key: 'amount', label: '追偿金额（分）', type: 'number' },
      { key: 'proofNo', label: '实际资金来源凭证', maxlength: 100 }
    ],
    toFormData: () => ({ amount: 0, proofNo: '' }),
    onSubmit: (data, row) => post(`/recoveries/${encodeURIComponent(row.recoveryNo)}/recover`, data)
  },
  loadData: ({ page, pageSize }) => funds('/recoveries', page, pageSize)
};

const subsidyConfig: AdminListConfig = {
  title: '平台补贴凭证',
  columns: [
    { title: '补贴编号', key: 'subsidyNo', minWidth: 160 },
    { title: '订单号', key: 'bizNo', minWidth: 160 },
    { title: '主体', key: 'subjectId', width: 100 },
    { title: '资金渠道', key: 'channel', width: 100 },
    { title: '出资商户', key: 'payerMerchantNo', minWidth: 150 },
    { title: '申请(元)', key: 'amount', render: renderMoney('amount') },
    { title: '核证(元)', key: 'confirmedAmount', render: renderMoney('confirmedAmount') },
    { title: '凭证', key: 'proofNo', minWidth: 150 },
    { title: '申请人', key: 'proposedBy' },
    { title: '复核人', key: 'approvedBy' },
    {
      title: '状态',
      key: 'status',
      render: renderTag(
        'status',
        statusMap({ PENDING: ['待复核', 'warning'], CONFIRMED: ['已确认', 'success'], CANCELED: ['已撤销', 'default'] })
      )
    },
    { title: '撤销人', key: 'cancelledBy' },
    { title: '撤销原因', key: 'cancelReason', minWidth: 120 }
  ],
  toolbar: [{ label: '登记补贴', type: 'primary', modal: 'add' }],
  rowActions: [
    { label: '核证到账', type: 'success', modal: 'edit', visible: row => row.status === 'PENDING' },
    {
      label: '撤销待复核',
      type: 'warning',
      reasonPrompt: '请填写撤销原因',
      visible: row => row.status === 'PENDING',
      handler: (row, reason) => post(`/subsidies/${encodeURIComponent(row.subsidyNo)}/cancel`, { reason })
    }
  ],
  form: {
    title: '平台补贴凭证',
    fields: [
      { key: 'subsidyNo', label: '补贴编号', disabled: form => Boolean(form.editing) },
      { key: 'orderNo', label: '储值订单号', visible: form => !form.editing },
      { key: 'subjectId', label: '收益主体ID', type: 'number', visible: form => !form.editing },
      {
        key: 'channel',
        label: '资金渠道',
        type: 'select',
        options: [
          { label: '微信', value: 'WXPAY' },
          { label: '易宝', value: 'YEEPAY' }
        ],
        visible: form => !form.editing
      },
      { key: 'merchantNo', label: '出资商户号', visible: form => !form.editing },
      { key: 'amount', label: '申请金额（分）', type: 'number', visible: form => !form.editing },
      { key: 'received', label: '实际到账补贴（分）', type: 'number', visible: form => Boolean(form.editing) },
      { key: 'proofNo', label: '渠道到账凭证', visible: form => Boolean(form.editing) }
    ],
    toFormData: row => ({ editing: true, subsidyNo: row.subsidyNo, received: 0, proofNo: '' }),
    onSubmit: (data, row) =>
      row
        ? post(`/subsidies/${encodeURIComponent(row.subsidyNo)}/confirm`, {
            received: data.received,
            proofNo: data.proofNo
          })
        : post('/subsidies', {
            subsidyNo: data.subsidyNo,
            orderNo: data.orderNo,
            subjectId: data.subjectId,
            channel: data.channel,
            merchantNo: data.merchantNo,
            amount: data.amount
          })
  },
  loadData: ({ page, pageSize }) => funds('/subsidies', page, pageSize)
};
</script>

<template>
  <NTabs type="line">
    <NTabPane name="issues" tab="对账异常"><AdminListPage :config="config" /></NTabPane>
    <NTabPane name="recovery" tab="资金追偿"><AdminListPage :config="recoveryConfig" /></NTabPane>
    <NTabPane name="subsidy" tab="平台补贴"><AdminListPage :config="subsidyConfig" /></NTabPane>
  </NTabs>
</template>

<style scoped></style>
