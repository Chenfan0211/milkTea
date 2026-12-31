<script setup lang="ts">
import { useRoute } from 'vue-router';
import AdminDetailPage from '@/views/_shared/AdminDetailPage.vue';
import type { DetailGroup } from '@/views/_shared/AdminDetailPage.vue';
import { useAdminStore } from '@/store/modules/admin';
import { fetchAdminSnapshotDetail } from '@/service/api/finance';
import { formatDateTime, formatFen } from '@/views/_shared/render';
import { splitComposition } from '@/views/finance/snapshot/split-parties';

const store = useAdminStore();
const route = useRoute();

const statusLabel = (v: string) => ({ valid: '有效', invalid: '已作废' })[v] ?? v;
const totalCheckLabel = (v: string) => ({ 一致: '一致', 不一致: '不一致', ok: '一致', mismatch: '不一致' })[v] ?? v;
const money = (v: any) => `¥${formatFen(v)}`;
const formatParties = (parties: ReturnType<typeof splitComposition>['currentParties']) =>
  parties.length ? parties.map(item => `${item.label} ${money(item.amount)}`).join(' · ') : '—';
const orderTypeText = (row: any) => splitComposition(row).orderTypeLabel;
const currentPartyText = (row: any) => formatParties(splitComposition(row).currentParties);
const legacyPartyText = (row: any) => {
  const composition = splitComposition(row);
  return composition.isLegacyMall ? formatParties(composition.legacyParties) : '—';
};

type StoredValueFunding = {
  subjectId: number;
  settlementId: number;
  amount: number;
  wxConfirmedAmount: number;
  yeepayTargetAmount: number;
  yeepayConfirmedAmount: number;
  pendingAmount: number;
  pendingReturnAmount: number;
};

function storedValueFundingText(row: { storedValueFunding?: StoredValueFunding[] }) {
  return (
    row.storedValueFunding
      ?.map(
        funding =>
          `主体 ${funding.subjectId} / 结算 ${funding.settlementId}：净额 ${money(funding.amount)}，微信确认 ${money(funding.wxConfirmedAmount)}，易宝确认 ${money(funding.yeepayConfirmedAmount)}/${money(funding.yeepayTargetAmount)}，待清算 ${money(funding.pendingAmount)}，待退回 ${money(funding.pendingReturnAmount)}`
      )
      .join('；') || '—'
  );
}

/**
 * 详情数据来源：优先查后端接口（含 order_item 聚合出的商品摘要）。
 * 原实现只读 store 内存，刷新/直接打开 URL 时会展示本地 seed 假快照。
 */
async function fetchRow() {
  const id = Number(route.query.id);
  if (Number.isFinite(id) && id > 0) {
    try {
      return await fetchAdminSnapshotDetail(id);
    } catch {
      // 接口失败再回退内存缓存，避免详情页空白
    }
  }
  return store.snapshots.find((item: any) => String(item.id) === String(route.query.id)) ?? null;
}

const groups: DetailGroup[] = [
  {
    title: '基础信息',
    fields: [
      { label: '快照号', key: 'snapshotNo' },
      { label: '订单号', key: 'orderNo' },
      { label: '订单类型', render: (r: any) => orderTypeText(r) },
      {
        label: '当前口径',
        render: (r: any) =>
          splitComposition(r).isPromotion
            ? '商城归属分佣'
            : r.orderType === 'MALL'
              ? '历史商城三方分账'
              : '门店订单分账'
      },
      { label: '规则版本', key: 'promotionRuleVersion' },
      { label: '归属人ID', key: 'promotionOwnerUserId' },
      { label: '个人收益主体ID', key: 'promotionOwnerSubjectId' },
      {
        label: '佣金类型',
        render: (r: any) => (r.promotionFirstOrder == null ? '—' : r.promotionFirstOrder ? '首单' : '复购')
      },
      { label: '商品信息', render: (r: any) => r.summary || '—' },
      { label: '商品件数', render: (r: any) => String(r.itemCount ?? 0) },
      { label: '合计校验', render: (r: any) => totalCheckLabel(r.totalCheck) },
      { label: '状态', render: (r: any) => statusLabel(r.status) },
      { label: '创建时间', render: (r: any) => formatDateTime(r.createTime) }
    ]
  },
  {
    title: '分账金额（元）',
    fields: [
      { label: '当前分佣关系', render: (r: any) => currentPartyText(r) },
      {
        label: '归属佣金冲回',
        render: (r: any) => (r.refundPromotionCommission == null ? '—' : money(r.refundPromotionCommission))
      },
      {
        label: '区域奖励冲回',
        render: (r: any) => (r.refundPromotionRegionReward == null ? '—' : money(r.refundPromotionRegionReward))
      },
      {
        label: '归属佣金净额',
        render: (r: any) => (r.netPromotionCommission == null ? '—' : money(r.netPromotionCommission))
      },
      {
        label: '区域奖励净额',
        render: (r: any) => (r.netPromotionRegionReward == null ? '—' : money(r.netPromotionRegionReward))
      },
      { label: '平台分佣', render: (r: any) => money(r.platformCommission) },
      { label: '平台提成', render: (r: any) => money(r.platformBonus) },
      { label: '平台合计', render: (r: any) => money(r.platformAmount) },
      { label: '储值资金归集', render: storedValueFundingText },
      { label: '历史已结算调整', render: (r: any) => legacyPartyText(r) }
    ]
  }
];
</script>

<template>
  <AdminDetailPage title="分账快照详情" back-path="/finance/snapshot" :groups="groups" :fetch-row="fetchRow" />
</template>
