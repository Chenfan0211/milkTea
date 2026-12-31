<script setup lang="ts">
defineOptions({
  name: 'FinanceWithdraw'
});

import { ref, computed, watch } from 'vue';
import { fetchWithdrawalChannels } from '@/service/api/crud';
import type { WithdrawalChannel } from '@/service/api/crud';
import AdminListPage from '@/views/_shared/AdminListPage.vue';
import type { AdminListConfig } from '@/views/_shared/types';
import type { SearchField, RowAction } from '@/views/_shared/types';
import type { DataTableColumns } from 'naive-ui';
import { useAdminStore } from '@/store/modules/admin';
import { renderTag, statusMap, renderMoney, renderDateTime, formatFen } from '@/views/_shared/render';
import { financeRoleLabel } from '../role-label';

const store = useAdminStore();
const withdrawVisible = ref(false);
const withdrawSubjectId = ref<number | null>(null);
const withdrawAmount = ref<number | null>(null);
const channels = ref<WithdrawalChannel[]>([]);
const fundChannel = ref<string | null>(null);
const submitting = ref(false);
const selectedChannel = computed(() => channels.value.find(c => c.fundChannel === fundChannel.value));
const attemptStorage = 'milkTea:admin-withdraw-attempts';
let attempts: Record<string, string> = {};
let channelRequestVersion = 0;
function loadAttempts() {
  try {
    const raw = sessionStorage.getItem(attemptStorage);
    if (raw) attempts = JSON.parse(raw) as Record<string, string>;
  } catch {
    /* 本页仍保留请求编号 */
  }
}
function saveAttempts() {
  try {
    sessionStorage.setItem(attemptStorage, JSON.stringify(attempts));
  } catch {
    /* 保留内存记录 */
  }
}
const channelName = (channel: string) =>
  (({ WXPAY: '微信', YEEPAY: '易宝', MOCK: '模拟' }) as Record<string, string>)[channel] || channel;
watch(withdrawSubjectId, async id => {
  const version = ++channelRequestVersion;
  channels.value = [];
  fundChannel.value = null;
  if (!id) return;
  const account = store.subjectAccounts.find(a => a.subjectId === id);
  const subject = store.subjects.find(s => s.id === id);
  if (!account || !subject?.boundUserId) return;
  try {
    const result = await fetchWithdrawalChannels(
      Number(subject.boundUserId),
      id,
      String(account.roleType).toUpperCase()
    );
    if (withdrawSubjectId.value !== id || version !== channelRequestVersion) return;
    channels.value = result;
    fundChannel.value = result.find(c => c.enabled && c.availableAmount > 0)?.fundChannel ?? null;
  } catch {
    if (version === channelRequestVersion) window.$message?.error('未能核实经营方渠道余额，请稍后重试');
  }
});
const columns: DataTableColumns<any> = [
  { title: '申请人', key: 'nickName', width: 140 },
  { title: '角色', key: 'roleType', width: 100, render: row => financeRoleLabel(row.roleType) },
  { title: '金额(元)', key: 'amount', width: 110, align: 'right', render: renderMoney('amount') },
  { title: '资金渠道', key: 'fundChannel', width: 110, render: row => channelName(row.fundChannel || '') },
  {
    title: '实际到账(元)',
    key: 'actualReceivedAmount',
    width: 130,
    render: row => (row.actualReceivedAmount == null ? '待确认' : formatFen(row.actualReceivedAmount))
  },
  {
    title: '手续费(元)',
    key: 'fee',
    width: 110,
    render: row => (row.actualReceivedAmount == null ? '待确认' : formatFen(row.fee))
  },
  {
    title: '状态',
    key: 'status',
    width: 110,
    render: renderTag(
      'status',
      statusMap({
        APPLIED: ['待审核', 'warning'],
        AUDITING: ['审核中', 'info'],
        APPROVED: ['已通过', 'success'],
        PROCESSING: ['出款中', 'info'],
        PAID: ['已出款', 'success'],
        REJECTED: ['已驳回', 'error'],
        FAILED: ['出款失败', 'error']
      })
    )
  },
  { title: '申请时间', key: 'applyTime', width: 170, render: renderDateTime('applyTime') },
  { title: '审核人', key: 'reviewer', width: 110, render: (row: any) => row.reviewer || '—' }
];
const searchFields: SearchField[] = [
  { key: 'nickName', label: '申请人', placeholder: '昵称' },
  {
    key: 'status',
    label: '状态',
    type: 'select',
    options: [
      { label: '待审核', value: 'APPLIED' },
      { label: '审核中', value: 'AUDITING' },
      { label: '出款中', value: 'PROCESSING' },
      { label: '已出款', value: 'PAID' },
      { label: '已通过', value: 'APPROVED' },
      { label: '已驳回', value: 'REJECTED' },
      { label: '出款失败', value: 'FAILED' }
    ]
  }
];
const toolbar: RowAction[] = [
  {
    label: '发起提现',
    type: 'primary',
    handler: () => {
      withdrawVisible.value = true;
    }
  }
];
const rowActions: RowAction[] = [
  {
    label: '通过',
    type: 'success',
    reasonPrompt: '确认通过该提现申请？（请填写备注）',
    handler: (row, reason) => store.reviewWithdraw(row.id, true, reason),
    visible: row => row.status === 'APPLIED' || row.status === 'AUDITING'
  },
  {
    label: '驳回',
    type: 'error',
    reasonPrompt: '确认驳回该提现申请？（请填写备注）',
    handler: (row, reason) => store.reviewWithdraw(row.id, false, reason),
    visible: row => row.status === 'APPLIED' || row.status === 'AUDITING'
  }
];
const config: AdminListConfig = {
  title: '提现管理',
  remoteKey: 'withdrawals',
  // 「申请人」列与「发起提现」下拉依赖 subjects / subjectAccounts，需预加载
  remoteDeps: ['subjects', 'subjectAccounts'],
  columns,
  searchFields,
  toolbar,
  rowActions,
  loadData: async ({ page, pageSize, search }) => store.queryRemote('withdrawals', search, page, pageSize)
};

async function submitWithdraw() {
  if (submitting.value) return;
  if (!withdrawSubjectId.value) {
    window.$message?.warning('请选择经营方');
    return;
  }
  if (!withdrawAmount.value || withdrawAmount.value <= 0) {
    window.$message?.warning('请输入提现金额');
    return;
  }
  if (
    !fundChannel.value ||
    !selectedChannel.value?.enabled ||
    Math.round(withdrawAmount.value * 100) > selectedChannel.value.availableAmount
  ) {
    window.$message?.warning('请选择有可用余额的资金渠道');
    return;
  }
  const subject = withdrawSubjectId.value;
  const amount = withdrawAmount.value;
  const channel = fundChannel.value;
  const owner = store.subjects.find(s => s.id === subject)?.boundUserId;
  if (!owner || !Number.isSafeInteger(Math.round(amount * 100)) || Number(amount.toFixed(2)) !== amount) return;
  const attemptScope = `${owner}:${subject}:${channel}:${Math.round(amount * 100)}`;
  loadAttempts();
  const key = attempts[attemptScope] || `withdraw-${Date.now()}-${Math.random().toString(36).slice(2)}`;
  attempts[attemptScope] = key;
  saveAttempts();
  submitting.value = true;
  try {
    if (!(await store.applyWithdraw(subject, amount, channel, key))) return;
    if (attempts[attemptScope] === key) {
      attempts = Object.fromEntries(Object.entries(attempts).filter(([scope]) => scope !== attemptScope));
      saveAttempts();
    }
    withdrawVisible.value = false;
    withdrawSubjectId.value = null;
    withdrawAmount.value = null;
  } catch {
    window.$message?.warning('提现申请结果待确认，请使用原请求重试');
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <div class="page-root">
    <AdminListPage :config="config" />

    <NModal
      v-model:show="withdrawVisible"
      preset="card"
      title="发起提现"
      class="w-480px"
      :mask-closable="!submitting"
      :closable="!submitting"
    >
      <NSelect
        v-model:value="withdrawSubjectId"
        :options="
          store.subjectAccounts
            .filter(a => a.roleType !== 'platform')
            .map(a => ({
              label: `${a.subjectName}（${financeRoleLabel(a.roleType)}，可提现 ¥${formatFen(a.availableBalance)}）`,
              value: a.subjectId
            }))
        "
        clearable
        filterable
        :disabled="submitting"
        placeholder="选择经营方"
      />
      <NSelect
        v-model:value="fundChannel"
        class="mt-12px"
        placeholder="选择资金渠道"
        :disabled="submitting"
        :options="
          channels.map(c => ({
            label: `${channelName(c.fundChannel)}（可提 ¥${formatFen(c.availableAmount)}）`,
            value: c.fundChannel,
            disabled: !c.enabled
          }))
        "
      />
      <NInputNumber
        v-model:value="withdrawAmount"
        :min="0"
        :precision="2"
        :disabled="submitting"
        placeholder="提现金额（元）"
        class="mt-12px w-full"
      />
      <div class="mt-16px flex flex-wrap justify-end gap-12px">
        <NButton :disabled="submitting" @click="withdrawVisible = false">取消</NButton>
        <NButton type="primary" :loading="submitting" @click="submitWithdraw">确定</NButton>
      </div>
    </NModal>
  </div>
</template>

<style scoped></style>
