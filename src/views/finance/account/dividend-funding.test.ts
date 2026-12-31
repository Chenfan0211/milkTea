import assert from 'node:assert/strict';
import test from 'node:test';
import type { PromotionDividendDetail } from '@/service/api/promotion';
import { channelMoney, fundingStatusLabel, summarizeDividendFunding } from './dividend-funding';

function detail(overrides: Partial<PromotionDividendDetail>): PromotionDividendDetail {
  return {
    id: 1,
    userId: 1,
    subjectId: 1,
    tier: 'PRINCIPAL',
    rateBps: 500,
    performance: 10000,
    amount: 500,
    ...overrides
  };
}

test('本地分红批次分开汇总微信、易宝、其他及待渠道清算余额', () => {
  const result = summarizeDividendFunding([
    detail({
      wxAmount: 200,
      yeepayAmount: 250,
      otherAmount: 50,
      pendingChannelAmount: 300,
      fundingStatus: 'PENDING_CHANNEL'
    }),
    detail({
      id: 2,
      userId: 2,
      wxAmount: 500,
      yeepayAmount: 0,
      otherAmount: 0,
      pendingChannelAmount: 0,
      fundingStatus: 'AVAILABLE'
    })
  ]);
  assert.deepEqual(result, {
    wxAmount: 700,
    yeepayAmount: 250,
    yeepayConfirmedAmount: null,
    otherAmount: 50,
    pendingChannelAmount: 300,
    pendingReturnAmount: null,
    hasPending: true,
    hasReturnPending: false,
    hasUnknown: false,
    status: 'PENDING_CHANNEL'
  });
  assert.equal(fundingStatusLabel(result.status), '待渠道清算');
  assert.equal(channelMoney(result.pendingChannelAmount), '¥3.00');
});

test('渠道资金可用只表示渠道已具备资金，不宣称外部已发放', () => {
  const result = summarizeDividendFunding([
    detail({ wxAmount: 500, yeepayAmount: 0, otherAmount: 0, pendingChannelAmount: 0, fundingStatus: 'AVAILABLE' })
  ]);
  assert.equal(fundingStatusLabel(result.status), '渠道资金可用');
  assert.equal(channelMoney(result.pendingChannelAmount), '¥0.00');
});

test('旧数据和空批次不被误判为渠道资金已落实', () => {
  const result = summarizeDividendFunding([detail({ wxAmount: 500 })]);
  assert.equal(result.hasUnknown, true);
  assert.equal(result.status, null);
  assert.equal(result.pendingChannelAmount, null);
  assert.equal(fundingStatusLabel(result.status), '渠道状态未知');
  assert.equal(channelMoney(result.pendingChannelAmount), '—');
  assert.equal(summarizeDividendFunding([]).status, null);
});

test('已实账划转的易宝分红及待退回金额独立汇总', () => {
  const result = summarizeDividendFunding([
    detail({
      wxAmount: 200,
      yeepayAmount: 300,
      otherAmount: 0,
      yeepayConfirmedAmount: 300,
      pendingChannelAmount: 0,
      pendingReturnAmount: 80,
      fundingStatus: 'RETURN_PENDING'
    })
  ]);
  assert.equal(result.yeepayConfirmedAmount, 300);
  assert.equal(result.pendingReturnAmount, 80);
  assert.equal(result.status, 'RETURN_PENDING');
  assert.equal(fundingStatusLabel(result.status), '待渠道退回');
});
