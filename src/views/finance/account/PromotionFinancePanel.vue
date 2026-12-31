<script setup lang="ts">
import { computed, ref } from 'vue';
import { useRouter } from 'vue-router';
import { NAlert, NButton, NDataTable, NDescriptions, NDescriptionsItem, NModal, NSpin } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import { fetchPromotionAccounts, fetchPromotionDividends, fetchPromotionDividendDetail } from '@/service/api/promotion';
import type {
  PromotionDividend,
  PromotionDividendAdjustment,
  PromotionDividendDetail,
  PromotionDividendFundRequest
} from '@/service/api/promotion';
import AdminListPage from '@/views/_shared/AdminListPage.vue';
import type { AdminListConfig } from '@/views/_shared/types';
import { formatDate, formatFen, renderDateTime, renderMoney, renderTag, statusMap } from '@/views/_shared/render';
import { identityLabel, formatRate } from '@/views/subject/leader/promotion-rules';
import { channelMoney, fundingStatusLabel, summarizeDividendFunding } from './dividend-funding';

const props = defineProps<{ mode: 'accounts' | 'dividends' }>();
const router = useRouter();

const accountConfig: AdminListConfig = {
  title: '个人收益账户',
  searchFields: [{ key: 'keyword', label: '用户', placeholder: '用户ID、收益主体ID或昵称' }],
  columns: [
    { title: '用户ID', key: 'userId', width: 120 },
    { title: '收益主体ID', key: 'subjectId', width: 130 },
    { title: '用户昵称', key: 'nickName', minWidth: 150 },
    {
      title: '本地可用余额(元)',
      key: 'availableBalance',
      width: 130,
      align: 'right',
      render: renderMoney('availableBalance')
    },
    {
      title: '实际可提现(元)',
      key: 'withdrawableBalance',
      width: 140,
      align: 'right',
      render: row => channelMoney(row.withdrawableBalance)
    },
    {
      title: '微信可提现(元)',
      key: 'wxAvailable',
      width: 140,
      render: row => {
        const channel = row.channels?.find((c: { fundChannel: string }) => c.fundChannel === 'WXPAY');
        return channel?.enabled ? channelMoney(channel.availableAmount) : '暂未启用';
      }
    },
    {
      title: '易宝可提现(元)',
      key: 'yeepayAvailable',
      width: 140,
      render: row => {
        const channel = row.channels?.find((c: { fundChannel: string }) => c.fundChannel === 'YEEPAY');
        return channel?.enabled ? channelMoney(channel.availableAmount) : '暂未启用';
      }
    },
    {
      title: '待渠道清算(元)',
      key: 'pendingChannelAmount',
      width: 140,
      align: 'right',
      render: row => channelMoney(row.pendingChannelAmount)
    },
    { title: '冻结余额(元)', key: 'frozenBalance', width: 130, align: 'right', render: renderMoney('frozenBalance') },
    { title: '累计收益(元)', key: 'totalIncome', width: 130, align: 'right', render: renderMoney('totalIncome') },
    { title: '累计提现(元)', key: 'totalWithdrawn', width: 130, align: 'right', render: renderMoney('totalWithdrawn') }
  ],
  rowActions: [
    {
      label: '查看流水',
      type: 'info',
      handler: row => router.push({ name: 'finance_flow', query: { subjectId: String(row.subjectId) } })
    }
  ],
  loadData: async ({ page, pageSize, search }) => {
    const result = await fetchPromotionAccounts({
      current: page,
      size: pageSize,
      search: String(search.keyword ?? '').trim() || undefined
    });
    return { data: result.records.map(row => ({ ...row, id: row.subjectId })), total: result.total };
  }
};

const status = statusMap({
  PENDING: ['待计提', 'warning'],
  PROCESSING: ['本地结算中', 'info'],
  SUCCESS: ['本地已结算', 'success'],
  COMPLETED: ['本地已完成', 'success'],
  FAILED: ['失败', 'error'],
  SETTLED: ['本地已结算', 'success'],
  ADJUSTMENT_PENDING: ['待退款冲正', 'warning'],
  VALID: ['有效', 'success'],
  ADJUSTED: ['已调整', 'info']
});
const channelStatus = statusMap({
  AVAILABLE: ['渠道资金可用', 'success'],
  PENDING_CHANNEL: ['待渠道清算', 'warning'],
  RETURN_PENDING: ['待渠道退回', 'warning']
});
const requestStatus = statusMap({
  NEW: ['待提交', 'warning'],
  PROCESSING: ['处理中', 'info'],
  SUCCESS: ['渠道成功', 'success'],
  FAIL: ['渠道失败', 'error'],
  REVIEW: ['待人工核查', 'warning']
});
const detailVisible = ref(false);
const detailLoading = ref(false);
const selectedId = ref<number | null>(null);
const detail = ref<PromotionDividend | null>(null);
const detailError = ref('');

async function loadDetail() {
  if (selectedId.value == null) return;
  const id = selectedId.value;
  detailLoading.value = true;
  detailError.value = '';
  detail.value = null;
  try {
    const result = await fetchPromotionDividendDetail(id);
    if (selectedId.value === id) detail.value = result;
  } catch (error: unknown) {
    if (selectedId.value === id)
      detailError.value = error instanceof Error ? error.message : '日分红明细查询失败，请重试';
  } finally {
    if (selectedId.value === id) detailLoading.value = false;
  }
}

function openDetail(row: PromotionDividend) {
  selectedId.value = row.id;
  detailVisible.value = true;
  return loadDetail();
}

const dividendConfig: AdminListConfig = {
  title: '每日分红批次（北京时间）',
  searchFields: [{ key: 'keyword', label: '结算日期', placeholder: 'YYYY-MM-DD 或批次ID' }],
  columns: [
    { title: '批次ID', key: 'id', width: 90 },
    { title: '结算日期', key: 'statDate', width: 120, render: row => formatDate(row.statDate) },
    { title: '净实付(元)', key: 'paidAmount', width: 120, align: 'right', render: renderMoney('paidAmount') },
    {
      title: '分红前留存(元)',
      key: 'platformAmount',
      width: 140,
      align: 'right',
      render: renderMoney('platformAmount')
    },
    { title: '计提基数(元)', key: 'baseAmount', width: 120, align: 'right', render: renderMoney('baseAmount') },
    { title: '本地净分红(元)', key: 'totalAmount', width: 140, align: 'right', render: renderMoney('totalAmount') },
    { title: '本地结算状态', key: 'status', width: 135, render: renderTag('status', status) },
    { title: '创建时间', key: 'createTime', width: 170, render: renderDateTime('createTime') }
  ],
  rowActions: [{ label: '分红明细', type: 'info', handler: openDetail }],
  loadData: async ({ page, pageSize, search }) => {
    const result = await fetchPromotionDividends({
      current: page,
      size: pageSize,
      search: String(search.keyword ?? '').trim() || undefined
    });
    return { data: result.records, total: result.total };
  }
};

const detailColumns: DataTableColumns<PromotionDividendDetail> = [
  { title: '用户ID', key: 'userId', width: 90 },
  { title: '收益主体ID', key: 'subjectId', width: 100 },
  { title: '分红档位', key: 'tier', minWidth: 120, render: row => identityLabel(row.tier) },
  { title: '档位费率', key: 'rateBps', width: 100, render: row => formatRate(row.rateBps) },
  { title: '有效业绩(元)', key: 'performance', width: 125, align: 'right', render: renderMoney('performance') },
  { title: '原始分红(元)', key: 'originalAmount', width: 125, align: 'right', render: renderMoney('originalAmount') },
  { title: '本地净分红(元)', key: 'amount', width: 140, align: 'right', render: renderMoney('amount') },
  { title: '微信渠道金额', key: 'wxAmount', width: 130, align: 'right', render: row => channelMoney(row.wxAmount) },
  {
    title: '易宝渠道金额',
    key: 'yeepayAmount',
    width: 130,
    align: 'right',
    render: row => channelMoney(row.yeepayAmount)
  },
  {
    title: '其他渠道金额',
    key: 'otherAmount',
    width: 130,
    align: 'right',
    render: row => channelMoney(row.otherAmount)
  },
  {
    title: '易宝已确认(元)',
    key: 'yeepayConfirmedAmount',
    width: 140,
    align: 'right',
    render: row => channelMoney(row.yeepayConfirmedAmount)
  },
  {
    title: '待渠道退回(元)',
    key: 'pendingReturnAmount',
    width: 140,
    align: 'right',
    render: row => channelMoney(row.pendingReturnAmount)
  },
  {
    title: '待渠道清算(元)',
    key: 'pendingChannelAmount',
    width: 140,
    align: 'right',
    render: row => channelMoney(row.pendingChannelAmount)
  },
  {
    title: '渠道资金状态',
    key: 'fundingStatus',
    width: 135,
    render: row =>
      row.fundingStatus === 'AVAILABLE' ||
      row.fundingStatus === 'PENDING_CHANNEL' ||
      row.fundingStatus === 'RETURN_PENDING'
        ? renderTag('fundingStatus', channelStatus)(row)
        : fundingStatusLabel(row.fundingStatus)
  }
];

const requestColumns: DataTableColumns<PromotionDividendFundRequest> = [
  { title: '明细ID', key: 'detailId', width: 90 },
  { title: '请求编号', key: 'requestNo', minWidth: 160 },
  {
    title: '资金动作',
    key: 'direction',
    width: 90,
    render: row => (row.direction === 'PAY' ? '划转' : row.direction === 'RETURN' ? '退回' : row.direction)
  },
  { title: '请求金额(元)', key: 'amount', width: 120, align: 'right', render: renderMoney('amount') },
  { title: '渠道状态', key: 'status', width: 100, render: renderTag('status', requestStatus) },
  { title: '渠道流水', key: 'channelRef', minWidth: 140 },
  { title: '实际扣账(元)', key: 'debitFen', width: 125, align: 'right', render: row => channelMoney(row.debitFen) },
  { title: '实际入账(元)', key: 'creditFen', width: 125, align: 'right', render: row => channelMoney(row.creditFen) },
  { title: '渠道手续费(元)', key: 'feeFen', width: 125, align: 'right', render: row => channelMoney(row.feeFen) },
  {
    title: '平台手续费记账',
    key: 'feePosted',
    minWidth: 140,
    render: row => (row.direction !== 'PAY' || !row.feeFen ? '—' : row.feePosted ? '已记账' : row.feeError || '待记账')
  },
  { title: '处理信息', key: 'failureReason', minWidth: 180 },
  { title: '更新时间', key: 'updateTime', width: 160, render: renderDateTime('updateTime') }
];

const adjustmentColumns: DataTableColumns<PromotionDividendAdjustment> = [
  { title: '用户ID', key: 'userId', width: 95 },
  {
    title: '原业绩(元)',
    key: 'previous_performance',
    width: 115,
    align: 'right',
    render: renderMoney('previous_performance')
  },
  { title: '调整后业绩(元)', key: 'performance', width: 125, align: 'right', render: renderMoney('performance') },
  { title: '原分红(元)', key: 'previous_amount', width: 115, align: 'right', render: renderMoney('previous_amount') },
  { title: '净分红(元)', key: 'amount', width: 115, align: 'right', render: renderMoney('amount') },
  { title: '变动金额(元)', key: 'change_amount', width: 125, align: 'right', render: renderMoney('change_amount') },
  { title: '调整时间', key: 'create_time', width: 160, render: renderDateTime('create_time') }
];

const detailTotal = computed(() => (detail.value?.details ?? []).reduce((sum, row) => sum + Number(row.amount), 0));
const funding = computed(() => summarizeDividendFunding(detail.value?.details ?? []));
const config = computed(() => (props.mode === 'accounts' ? accountConfig : dividendConfig));
</script>

<template>
  <div class="promotion-finance-panel">
    <AdminListPage :key="mode" :config="config" />
    <NModal v-model:show="detailVisible" preset="card" title="每日分红结算与渠道资金明细" class="w-900px max-w-95vw">
      <NSpin :show="detailLoading">
        <NAlert v-if="detailError" type="error">
          {{ detailError }}
          <NButton size="tiny" @click="loadDetail">重新加载</NButton>
        </NAlert>
        <template v-else-if="detail">
          <NDescriptions bordered :column="2" class="mb-16px">
            <NDescriptionsItem label="批次ID">{{ detail.id }}</NDescriptionsItem>
            <NDescriptionsItem label="日期">{{ formatDate(detail.statDate) }}</NDescriptionsItem>
            <NDescriptionsItem label="净实付">¥{{ formatFen(detail.paidAmount) }}</NDescriptionsItem>
            <NDescriptionsItem label="分红前平台留存">¥{{ formatFen(detail.platformAmount) }}</NDescriptionsItem>
            <NDescriptionsItem label="计提基数">¥{{ formatFen(detail.baseAmount) }}</NDescriptionsItem>
            <NDescriptionsItem label="本地净分红">¥{{ formatFen(detail.totalAmount) }}</NDescriptionsItem>
            <NDescriptionsItem label="本地结算状态">
              {{ status[detail.status]?.label ?? detail.status }}
            </NDescriptionsItem>
            <NDescriptionsItem label="渠道资金状态">{{ fundingStatusLabel(funding.status) }}</NDescriptionsItem>
            <NDescriptionsItem label="微信渠道金额">{{ channelMoney(funding.wxAmount) }}</NDescriptionsItem>
            <NDescriptionsItem label="易宝渠道金额">{{ channelMoney(funding.yeepayAmount) }}</NDescriptionsItem>
            <NDescriptionsItem label="易宝已确认金额">
              {{ channelMoney(funding.yeepayConfirmedAmount) }}
            </NDescriptionsItem>
            <NDescriptionsItem label="其他渠道金额">{{ channelMoney(funding.otherAmount) }}</NDescriptionsItem>
            <NDescriptionsItem label="待渠道清算金额">
              {{ channelMoney(funding.pendingChannelAmount) }}
            </NDescriptionsItem>
            <NDescriptionsItem label="待渠道退回金额">
              {{ channelMoney(funding.pendingReturnAmount) }}
            </NDescriptionsItem>
          </NDescriptions>
          <NAlert v-if="funding.hasReturnPending" type="warning" class="mb-12px">
            本批次存在尚待渠道退回的分红，需核对退款调整与渠道请求结果。
          </NAlert>
          <NAlert v-if="funding.hasPending" type="warning" class="mb-12px">
            当前批次含待渠道清算资金。本地记账完成后，待清算金额仍需等待渠道资金落实。
          </NAlert>
          <NAlert v-if="funding.hasUnknown" type="info" class="mb-12px">
            部分明细尚无渠道资金记录，请以实际渠道对账结果为准。
          </NAlert>
          <NAlert v-if="detailTotal !== detail.totalAmount" type="warning" class="mb-12px">
            明细合计 ¥{{ formatFen(detailTotal) }} 与批次金额不一致，请核对结算流水。
          </NAlert>
          <NDataTable
            :columns="detailColumns"
            :data="detail.details ?? []"
            :row-key="row => row.id"
            :scroll-x="1740"
            :pagination="{ pageSize: 10, showSizePicker: true, pageSizes: [10, 20, 50] }"
          />
          <div v-if="detail.fundRequests?.length" class="mt-20px">
            <h3 class="mb-12px font-600">易宝资金划转与退回记录</h3>
            <NDataTable
              :columns="requestColumns"
              :data="detail.fundRequests"
              :row-key="row => row.id"
              :scroll-x="1555"
              :pagination="{ pageSize: 10 }"
            />
          </div>
          <div v-if="detail.adjustments?.length" class="mt-20px">
            <h3 class="mb-12px font-600">跨日退款分红调整记录</h3>
            <NDataTable
              :columns="adjustmentColumns"
              :data="detail.adjustments"
              :row-key="row => row.id"
              :scroll-x="850"
              :pagination="{ pageSize: 10 }"
            />
          </div>
        </template>
      </NSpin>
    </NModal>
  </div>
</template>

<style scoped>
.promotion-finance-panel {
  min-width: 0;
}
</style>
