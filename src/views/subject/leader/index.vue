<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { NTabPane, NTabs, NModal } from 'naive-ui';
import type { CrudPage } from '@/service/api/crud';
import { fetchLeaders, fetchUserLeaders } from '@/service/api/crud';
import type { PromotionQuery, PromotionRule, PromotionRuleValues } from '@/service/api/promotion';
import {
  fetchPromotionFans,
  fetchPromotionPartners,
  fetchPromotionPurchases,
  fetchPromotionRules,
  fetchPromotionStores,
  fetchPromotionUsers,
  fetchPromotionFanLogs,
  fetchPromotionLevelLogs,
  fetchPromotionRuleLogs,
  rebindPromotionFan,
  updatePromotionLevel,
  updatePromotionPartnerTiers,
  updatePromotionRule,
  updatePromotionStoreTier
} from '@/service/api/promotion';
import AdminListPage from '@/views/_shared/AdminListPage.vue';
import {
  formatDateTime,
  formatFen,
  payChannelLabel,
  renderDateTime,
  renderMoney,
  renderTag,
  statusMap
} from '@/views/_shared/render';
import type { AdminListConfig } from '@/views/_shared/types';
import PromotionCalculator from './PromotionCalculator.vue';
import {
  formatRate,
  hundredths,
  identityLabel,
  identityList,
  levelOptions,
  partnerTierOptions,
  positiveId,
  requiredReason,
  storeTierOptions
} from './promotion-rules';

defineOptions({ name: 'SubjectLeader' });

const route = useRoute();
const activeTab = ref('users');
const tabValues = ['users', 'fans', 'stores', 'partners', 'rules', 'calculator', 'orders', 'history'];
const initialSearch = computed(() => ({ keyword: typeof route.query.userId === 'string' ? route.query.userId : '' }));
watch(
  () => route.query.tab,
  tab => {
    if (typeof tab === 'string' && tabValues.includes(tab)) activeTab.value = tab;
  },
  { immediate: true }
);

const userSearch = [{ key: 'keyword', label: '用户', placeholder: '用户ID、昵称或手机号' }];
const blank = (value: unknown) => (value == null || value === '' ? '—' : String(value));
const sourceLabels: Record<string, string> = {
  INVITE: '邀请码',
  QR: '二维码',
  ADMIN: '后台操作',
  APP: '小程序',
  SHARE: '分享',
  BIND: '首次绑定',
  LEGACY_LEADER: '历史团长',
  LEGACY_REFERRER: '历史注册邀请',
  LEGACY_REFERRAL: '历史邀请记录',
  PAYMENT: '等级购买',
  PURCHASE: '等级购买',
  REFUND: '等级退款'
};
const logVisible = ref(false);
const logMode = ref<'fan' | 'level' | 'rule'>('fan');
const logUserId = ref<number | null>(null);
const logIdentity = ref('');

function openLogs(mode: 'fan' | 'level', userId: number) {
  logMode.value = mode;
  logUserId.value = userId;
  logVisible.value = true;
}

function openRuleLogs(identity: string) {
  logMode.value = 'rule';
  logIdentity.value = identity;
  logVisible.value = true;
}

const logConfig = computed<AdminListConfig>(() => {
  if (logMode.value === 'rule') {
    return {
      title: `${identityLabel(logIdentity.value)} · 分佣规则变更记录`,
      columns: [
        { title: '规则版本', key: 'ruleVersion', width: 105 },
        { title: '变更前', key: 'oldValue', minWidth: 220 },
        { title: '变更后', key: 'newValue', minWidth: 220 },
        { title: '操作人', key: 'operator', width: 105 },
        { title: '变更时间', key: 'createTime', width: 165, render: renderDateTime('createTime') }
      ],
      rowActions: [
        {
          label: '查看',
          type: 'info',
          detail: {
            title: '规则变更明细',
            groups: [
              {
                fields: [
                  { label: '规则版本', key: 'ruleVersion' },
                  { label: '操作人', key: 'operator' },
                  { label: '变更前（金额分，费率基点）', key: 'oldValue' },
                  { label: '变更后（金额分，费率基点）', key: 'newValue' }
                ]
              }
            ]
          }
        }
      ],
      loadData: async ({ page, pageSize }) => {
        const result = await fetchPromotionRuleLogs(logIdentity.value, { current: page, size: pageSize });
        return { data: result.records.map(row => ({ ...row, id: row.ruleVersion })), total: result.total };
      }
    };
  }
  const commonColumns = [
    {
      title: '操作来源',
      key: 'source',
      width: 100,
      render: (row: any) => sourceLabels[String(row.source)] ?? blank(row.source)
    },
    { title: '操作人', key: 'operator', width: 110, render: (row: any) => blank(row.operator) },
    { title: '操作原因', key: 'reason', minWidth: 140, render: (row: any) => blank(row.reason) },
    { title: '操作时间', key: 'createTime', width: 160, render: renderDateTime('createTime') }
  ];
  const fan = logMode.value === 'fan';
  return {
    title: `用户 ${logUserId.value ?? '—'} · ${fan ? '改绑记录' : '等级变更记录'}`,
    columns: [
      ...(fan
        ? [
            {
              title: '原归属人ID',
              key: 'oldParentUserId',
              width: 115,
              render: (row: any) => blank(row.oldParentUserId)
            },
            { title: '新归属人ID', key: 'parentUserId', width: 115 }
          ]
        : [
            { title: '原等级', key: 'oldLevel', width: 100, render: (row: any) => identityLabel(row.oldLevel) },
            { title: '新等级', key: 'newLevel', width: 100, render: (row: any) => identityLabel(row.newLevel) },
            { title: '购买订单', key: 'orderNo', width: 140, render: (row: any) => blank(row.orderNo) }
          ]),
      ...commonColumns
    ],
    loadData: async ({ page, pageSize }) => {
      if (logUserId.value == null) return { data: [], total: 0 };
      const params = { current: page, size: pageSize };
      const result = await (fan
        ? fetchPromotionFanLogs(logUserId.value, params)
        : fetchPromotionLevelLogs(logUserId.value, params));
      return { data: result.records.map((row, index) => ({ ...row, id: `${page}-${index}` })), total: result.total };
    }
  };
});

function loadPage<T>(
  fetch: (params: PromotionQuery) => Promise<CrudPage<T>>,
  key: keyof T
): AdminListConfig['loadData'] {
  return async ({ page, pageSize, search }) => {
    const result = await fetch({
      current: page,
      size: pageSize,
      search: String(search.keyword ?? '').trim() || undefined
    });
    return { data: result.records.map(row => ({ ...row, id: row[key] })), total: result.total };
  };
}

function serializeSubmit(action: (data: Record<string, any>, editing: any) => Promise<unknown>) {
  let pending = false;
  return async (data: Record<string, any>, editing: any) => {
    if (pending) throw new Error('正在保存，请稍候');
    pending = true;
    try {
      await action(data, editing);
      window.$message?.success('已保存');
    } finally {
      pending = false;
    }
  };
}

const usersConfig = computed<AdminListConfig>(() => ({
  title: '推广用户',
  initialSearch: initialSearch.value,
  searchFields: userSearch,
  columns: [
    { title: '用户ID', key: 'userId', width: 100 },
    { title: '昵称', key: 'nickName', minWidth: 120 },
    { title: '手机号', key: 'phone', minWidth: 130 },
    { title: '推广等级', key: 'promoterLevel', width: 110, render: row => identityLabel(row.promoterLevel) },
    { title: '邀请码', key: 'inviteCode', width: 110, render: row => blank(row.inviteCode) },
    { title: '门店档位', key: 'storeTiers', minWidth: 160, render: row => identityList(row.storeTiers) },
    { title: '合伙人档位', key: 'partnerTiers', minWidth: 160, render: row => identityList(row.partnerTiers) },
    { title: '收益主体ID', key: 'ownerSubjectId', width: 120, render: row => blank(row.ownerSubjectId) }
  ],
  rowActions: [
    { label: '调整等级', type: 'primary', modal: 'edit' },
    { label: '变更日志', type: 'info', handler: row => openLogs('level', row.userId) }
  ],
  form: {
    title: '调整推广等级',
    fields: [
      { key: 'level', label: '推广等级', type: 'select', options: levelOptions },
      { key: 'reason', label: '操作原因', type: 'textarea', placeholder: '必填，后台保留变更日志' }
    ],
    toFormData: row => ({ level: row.promoterLevel, reason: '' }),
    onSubmit: serializeSubmit(async (data, row) => {
      if (!levelOptions.some(option => option.value === data.level)) throw new Error('请选择有效的推广等级');
      await updatePromotionLevel(row.userId, data.level, requiredReason(data.reason));
    })
  },
  loadData: loadPage(fetchPromotionUsers, 'userId')
}));

const fansConfig = computed<AdminListConfig>(() => ({
  title: '直属粉丝绑定',
  initialSearch: initialSearch.value,
  searchFields: [{ key: 'keyword', label: '归属关系', placeholder: '归属人或粉丝用户ID、昵称' }],
  columns: [
    { title: '粉丝用户ID', key: 'fanUserId', width: 115 },
    { title: '粉丝昵称', key: 'fanNickName', minWidth: 130 },
    { title: '归属人用户ID', key: 'parentUserId', width: 130 },
    { title: '归属人昵称', key: 'parentNickName', minWidth: 135 },
    {
      title: '绑定来源',
      key: 'source',
      width: 120,
      render: row => sourceLabels[String(row.source)] ?? blank(row.source)
    },
    { title: '绑定时间', key: 'bindTime', width: 170, render: renderDateTime('bindTime') }
  ],
  toolbar: [{ label: '设置归属', type: 'primary', modal: 'add' }],
  rowActions: [
    { label: '改绑', type: 'warning', modal: 'edit' },
    { label: '改绑日志', type: 'info', handler: row => openLogs('fan', row.fanUserId) }
  ],
  form: {
    title: '设置或调整直属归属（仅影响新订单）',
    fields: [
      { key: 'fanUserId', label: '粉丝ID', type: 'number', disabled: form => form.existing === true },
      { key: 'parentUserId', label: '新归属人ID', type: 'number' },
      { key: 'reason', label: '改绑原因', type: 'textarea', placeholder: '必填，首次绑定及改绑均保留记录' }
    ],
    toFormData: row => ({ fanUserId: row.fanUserId, parentUserId: row.parentUserId, existing: true, reason: '' }),
    onSubmit: serializeSubmit(async (data, row) => {
      const fanId = positiveId(row?.fanUserId ?? data.fanUserId, '粉丝用户ID');
      const parentId = positiveId(data.parentUserId, '归属人用户ID');
      if (fanId === parentId) throw new Error('用户不能归属自己');
      await rebindPromotionFan(fanId, parentId, requiredReason(data.reason));
    })
  },
  loadData: loadPage(fetchPromotionFans, 'fanUserId')
}));

const storesConfig: AdminListConfig = {
  title: '门店档位',
  searchFields: [{ key: 'keyword', label: '门店', placeholder: '主体ID或门店名称' }],
  columns: [
    { title: '门店主体ID', key: 'subjectId', width: 120 },
    { title: '门店名称', key: 'name', minWidth: 160 },
    { title: '绑定用户ID', key: 'boundUserId', width: 130, render: row => blank(row.boundUserId) },
    {
      title: '分佣档位',
      key: 'identity',
      minWidth: 160,
      render: row => (row.identity === 'NONE' ? '未配置' : identityLabel(row.identity))
    }
  ],
  rowActions: [{ label: '配置档位', type: 'primary', modal: 'edit' }],
  form: {
    title: '配置门店分佣档位',
    fields: [
      {
        key: 'identity',
        label: '档位',
        type: 'select',
        options: [...storeTierOptions, { label: '未配置', value: 'NONE' }]
      }
    ],
    toFormData: row => ({ identity: row.identity || 'NONE' }),
    onSubmit: serializeSubmit(async (data, row) => {
      if (![...storeTierOptions.map(option => option.value), 'NONE'].includes(data.identity))
        throw new Error('请选择门店档位');
      await updatePromotionStoreTier(row.subjectId, data.identity);
    })
  },
  loadData: loadPage(fetchPromotionStores, 'subjectId')
};

const partnersConfig = computed<AdminListConfig>(() => ({
  title: '合伙人档位',
  initialSearch: initialSearch.value,
  searchFields: userSearch,
  columns: [
    { title: '用户ID', key: 'userId', width: 120 },
    { title: '昵称', key: 'nickName', minWidth: 130 },
    { title: '手机号', key: 'phone', width: 130 },
    { title: '合伙人档位', key: 'identities', minWidth: 200, render: row => identityList(row.identities) }
  ],
  rowActions: [{ label: '配置档位', type: 'primary', modal: 'edit' }],
  form: {
    title: '配置合伙人档位（多身份同类收益就高）',
    fields: [
      {
        key: 'identities',
        label: '合伙人档位',
        type: 'multiple',
        options: partnerTierOptions,
        placeholder: '可多选，清空表示无合伙人身份'
      }
    ],
    toFormData: row => ({ identities: row.identities ?? [] }),
    onSubmit: serializeSubmit(async (data, row) => {
      const values = (data.identities ?? []) as string[];
      if (!Array.isArray(values) || values.some(value => !partnerTierOptions.some(option => option.value === value))) {
        throw new Error('请选择有效的合伙人档位');
      }
      await updatePromotionPartnerTiers(row.userId, values);
    })
  },
  loadData: loadPage(fetchPromotionPartners, 'userId')
}));

const purchaseStatus = statusMap({
  UNPAID: ['待支付', 'warning'],
  PAID: ['已支付', 'success'],
  REFUNDING: ['退款中', 'info'],
  REFUNDED: ['已退款', 'success'],
  CANCELED: ['已取消', 'default'],
  CLOSED: ['已关闭', 'default']
});
const purchasesConfig: AdminListConfig = {
  title: '推广等级购买单（独立结算）',
  searchFields: [{ key: 'keyword', label: '购买单', placeholder: '订单号、用户ID、昵称或手机号' }],
  columns: [
    { title: '购买单号', key: 'orderNo', width: 170 },
    { title: '用户ID', key: 'userId', width: 100 },
    { title: '昵称', key: 'nickName', minWidth: 130 },
    { title: '原等级', key: 'previousLevel', width: 110, render: row => identityLabel(row.previousLevel) },
    { title: '目标等级', key: 'targetLevel', width: 110, render: row => identityLabel(row.targetLevel) },
    { title: '支付金额(元)', key: 'amount', width: 125, align: 'right', render: renderMoney('amount') },
    { title: '支付渠道', key: 'payChannel', width: 110, render: row => payChannelLabel(row.payChannel) },
    { title: '状态', key: 'payStatus', width: 110, render: renderTag('payStatus', purchaseStatus) },
    { title: '创建时间', key: 'createTime', width: 165, render: renderDateTime('createTime') }
  ],
  rowActions: [
    {
      label: '详情',
      type: 'info',
      detail: {
        title: '推广等级购买单详情',
        groups: [
          {
            title: '购买信息',
            fields: [
              { label: '购买单号', key: 'orderNo' },
              { label: '用户ID', key: 'userId' },
              { label: '昵称', key: 'nickName' },
              { label: '原等级', render: row => identityLabel(row.previousLevel) },
              { label: '购买等级', render: row => identityLabel(row.targetLevel) },
              { label: '支付金额', render: row => `¥${formatFen(row.amount)}` },
              { label: '状态', render: row => renderTag('payStatus', purchaseStatus)(row) },
              { label: '支付渠道', render: row => payChannelLabel(row.payChannel) },
              { label: '支付流水号', key: 'transactionId' },
              { label: '创建时间', render: row => formatDateTime(row.createTime) },
              { label: '支付时间', render: row => formatDateTime(row.paidAt) }
            ]
          },
          {
            title: '退款信息',
            fields: [
              { label: '退款单号', key: 'refundNo' },
              { label: '退款时间', render: row => formatDateTime(row.refundedAt) },
              { label: '可申请退款', render: row => (row.refundable ? '是' : '否') }
            ]
          }
        ]
      }
    }
  ],
  loadData: loadPage(fetchPromotionPurchases, 'orderNo')
};

const discountRule = (row: PromotionRule) => levelOptions.some(option => option.value === row.identity);

const rulesConfig: AdminListConfig = {
  title: '商城分佣规则（下单时锁定规则版本）',
  columns: [
    { title: '归属身份', key: 'identity', minWidth: 170, render: row => row.name || identityLabel(row.identity) },
    { title: '首单费率', key: 'firstRateBps', width: 110, align: 'right', render: row => formatRate(row.firstRateBps) },
    {
      title: '复购费率',
      key: 'repeatRateBps',
      width: 110,
      align: 'right',
      render: row => formatRate(row.repeatRateBps)
    },
    { title: '区域奖励(元/单)', key: 'regionReward', width: 135, align: 'right', render: renderMoney('regionReward') },
    {
      title: '日分红费率',
      key: 'dividendRateBps',
      width: 115,
      align: 'right',
      render: row => formatRate(row.dividendRateBps)
    },
    {
      title: '平台保底',
      key: 'platformMinBps',
      width: 100,
      align: 'right',
      render: row => formatRate(row.platformMinBps)
    },
    {
      title: '等级价格(元)',
      key: 'price',
      width: 120,
      align: 'right',
      render: row => (discountRule(row) ? renderMoney('price')(row) : '—')
    },
    {
      title: '商城折扣比例',
      key: 'discountBps',
      width: 120,
      render: row => (discountRule(row) ? formatRate(row.discountBps) : '—')
    },
    { title: '规则版本', key: 'ruleVersion', width: 120 }
  ],
  rowActions: [
    { label: '编辑', type: 'primary', modal: 'edit' },
    { label: '变更日志', type: 'info', handler: row => openRuleLogs(row.identity) }
  ],
  form: {
    title: '编辑费率及价格（只影响新订单）',
    fields: [
      { key: 'identity', label: '身份', disabled: () => true },
      {
        key: 'firstRate',
        label: '首单费率(%)',
        type: 'number',
        disabled: form => ['NONE', 'TOURIST'].includes(form.identity)
      },
      {
        key: 'repeatRate',
        label: '复购费率(%)',
        type: 'number',
        disabled: form => ['NONE', 'TOURIST'].includes(form.identity)
      },
      {
        key: 'regionYuan',
        label: '区域奖励(元)',
        type: 'number',
        disabled: form => !partnerTierOptions.some(option => option.value === form.identity)
      },
      {
        key: 'dividendRate',
        label: '分红费率(%)',
        type: 'number',
        disabled: form =>
          !partnerTierOptions.some(option => option.value === form.identity) &&
          !['AMBASSADOR', 'PRINCIPAL'].includes(form.identity)
      },
      { key: 'platformMin', label: '全局保底(%)', type: 'number' },
      {
        key: 'priceYuan',
        label: '等级价格(元)',
        type: 'number',
        disabled: form => !['VIP', 'AMBASSADOR', 'PRINCIPAL'].includes(form.identity)
      },
      {
        key: 'discount',
        label: '折扣比例(%)',
        type: 'number',
        disabled: form => !['VIP', 'AMBASSADOR', 'PRINCIPAL'].includes(form.identity),
        placeholder: '100 = 原价，90 = 九折'
      }
    ],
    toFormData: (row: PromotionRule) => ({
      identity: row.identity,
      firstRate: row.firstRateBps / 100,
      repeatRate: row.repeatRateBps / 100,
      regionYuan: row.regionReward / 100,
      dividendRate: row.dividendRateBps / 100,
      platformMin: row.platformMinBps / 100,
      priceYuan: row.price / 100,
      discount: row.discountBps / 100
    }),
    onSubmit: serializeSubmit(async (data, row: PromotionRule) => {
      const values: PromotionRuleValues = {
        firstRateBps: hundredths(data.firstRate, '首单费率', 10000),
        repeatRateBps: hundredths(data.repeatRate, '复购费率', 10000),
        regionReward: hundredths(data.regionYuan, '区域奖励'),
        dividendRateBps: hundredths(data.dividendRate, '分红费率', 10000),
        platformMinBps: hundredths(data.platformMin, '平台保底', 10000),
        price: hundredths(data.priceYuan, '等级价格'),
        discountBps: hundredths(data.discount, '折扣比例', 10000)
      };
      if (values.platformMinBps < 500) throw new Error('平台保底不能低于5%');
      if (values.discountBps === 0) throw new Error('折扣比例必须大于0%');
      await updatePromotionRule(row.identity, values);
    })
  },
  loadData: loadPage(fetchPromotionRules, 'identity')
};

const historyLeader = ref<number | null>(null);
const historyVisible = ref(false);
const historyConfig: AdminListConfig = {
  title: '历史团长（供旧订单查询）',
  searchFields: [{ key: 'keyword', label: '历史团长', placeholder: '主体名称或用户ID' }],
  columns: [
    { title: '团长主体ID', key: 'id', width: 120 },
    { title: '团长用户ID', key: 'boundUserId', width: 120 },
    { title: '名称', key: 'name', minWidth: 150 },
    { title: '用户昵称', key: 'boundUserNick', minWidth: 130 },
    {
      title: '可提现余额(元)',
      key: 'accountBalance',
      width: 150,
      align: 'right',
      render: renderMoney('accountBalance')
    },
    { title: '状态', key: 'status', width: 100, render: row => (row.status === 'active' ? '启用（历史）' : '停用') }
  ],
  rowActions: [
    {
      label: '历史归属',
      type: 'info',
      visible: row => row.boundUserId != null,
      handler: row => {
        historyLeader.value = row.boundUserId;
        historyVisible.value = true;
      }
    }
  ],
  loadData: async ({ page, pageSize, search }) => {
    const result = await fetchLeaders({
      current: page,
      size: pageSize,
      search: search.keyword || undefined,
      status: 'all'
    });
    return { data: result.records, total: result.total };
  }
};

const historyMemberConfig: AdminListConfig = {
  title: '历史直属归属',
  columns: [
    { title: '用户ID', key: 'userId', width: 120 },
    { title: '昵称', key: 'userNick', minWidth: 120 },
    { title: '手机号', key: 'userPhone', minWidth: 130 }
  ],
  loadData: async ({ page, pageSize }) => {
    if (historyLeader.value == null) return { data: [], total: 0 };
    const result = await fetchUserLeaders({ leaderUserId: historyLeader.value, current: page, size: pageSize });
    return { data: result.records.map(row => ({ ...row, id: row.userId })), total: result.total };
  }
};
</script>

<template>
  <div class="promotion-page">
    <NTabs v-model:value="activeTab" type="line" animated>
      <NTabPane name="users" tab="推广用户" display-directive="if">
        <AdminListPage :key="initialSearch.keyword" :config="usersConfig" />
      </NTabPane>
      <NTabPane name="fans" tab="直属粉丝" display-directive="if">
        <AdminListPage :key="initialSearch.keyword" :config="fansConfig" />
      </NTabPane>
      <NTabPane name="stores" tab="门店档位" display-directive="if"><AdminListPage :config="storesConfig" /></NTabPane>
      <NTabPane name="partners" tab="合伙人档位" display-directive="if">
        <AdminListPage :key="initialSearch.keyword" :config="partnersConfig" />
      </NTabPane>
      <NTabPane name="rules" tab="规则配置" display-directive="if"><AdminListPage :config="rulesConfig" /></NTabPane>
      <NTabPane name="calculator" tab="分佣试算" display-directive="if"><PromotionCalculator /></NTabPane>
      <NTabPane name="orders" tab="等级购买单" display-directive="if">
        <AdminListPage :config="purchasesConfig" />
      </NTabPane>
      <NTabPane name="history" tab="历史团长" display-directive="if">
        <AdminListPage :config="historyConfig" />
      </NTabPane>
    </NTabs>
    <NModal v-model:show="historyVisible" preset="card" title="历史归属用户" class="w-720px">
      <AdminListPage v-if="historyVisible" :key="historyLeader ?? ''" :config="historyMemberConfig" />
    </NModal>
    <NModal v-model:show="logVisible" preset="card" title="推广业务变更记录" class="w-900px max-w-95vw">
      <AdminListPage v-if="logVisible" :key="`${logMode}-${logUserId}-${logIdentity}`" :config="logConfig" />
    </NModal>
  </div>
</template>

<style scoped>
.promotion-page {
  min-width: 0;
}
</style>
