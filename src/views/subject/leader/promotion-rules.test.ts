import assert from 'node:assert/strict';
import test from 'node:test';
import type { PromotionRule } from '@/service/api/promotion';
import { calculatePromotionSplit, hundredths, positiveId, requiredReason } from './promotion-rules';

function rule(identity: string, firstRateBps: number, repeatRateBps: number, regionReward = 0): PromotionRule {
  return {
    identity,
    name: identity,
    firstRateBps,
    repeatRateBps,
    regionReward,
    dividendRateBps: 0,
    platformMinBps: 500,
    ruleVersion: 1,
    price: 0,
    discountBps: 10000
  };
}

test('十一档费率逐一满足平台留存和资金守恒', () => {
  const rows = [
    rule('STORE_IN_STORE', 1500, 500),
    rule('STORE_STANDARD', 2000, 500),
    rule('PARTNER_COUNTY', 2000, 200, 50),
    rule('PARTNER_DISTRICT', 2000, 300, 40),
    rule('PARTNER_CITY', 2000, 400, 30),
    rule('PARTNER_PROVINCE', 2000, 500, 20),
    rule('TOURIST', 0, 0),
    rule('VIP', 1000, 200),
    rule('AMBASSADOR', 1500, 300),
    rule('PRINCIPAL', 2000, 500),
    rule('NONE', 0, 0)
  ];
  for (const row of rows) {
    for (const first of [true, false]) {
      const part = calculatePromotionSplit(10000, 4500, [row], first);
      assert.equal(part.commission, first ? row.firstRateBps : row.repeatRateBps);
      assert.equal(part.regionReward, row.regionReward);
      assert.ok(part.platform >= 500);
      assert.equal(part.cost + part.commission + part.regionReward + part.platform, 10000);
    }
  }
});

test('多身份就高、低毛利先扣区域奖励且保护平台保底', () => {
  const roles = [rule('PARTNER_COUNTY', 2000, 200, 50), rule('AMBASSADOR', 1500, 300)];
  const repeat = calculatePromotionSplit(10000, 4500, roles, false);
  assert.equal(repeat.commission, 300);
  assert.equal(repeat.regionReward, 50);
  assert.equal(repeat.platform, 5150);
  const capped = calculatePromotionSplit(10000, 8000, roles, true);
  assert.equal(capped.commission, 1450);
  assert.equal(capped.platform, 500);
  assert.equal(calculatePromotionSplit(10000, 9600, roles, true).orderable, false);
});

test('费率、金额精确到分及基点且拒绝不合法的管理输入', () => {
  assert.equal(hundredths(5, '保底'), 500);
  assert.equal(hundredths(0.5, '奖励'), 50);
  assert.equal(hundredths(0.29, '奖励'), 29);
  assert.throws(() => hundredths(0.001, '奖励'));
  assert.throws(() => hundredths(-1, '奖励'));
  assert.throws(() => hundredths(100.01, '费率', 10000));
  assert.throws(() => positiveId(0, '用户ID'));
  assert.throws(() => requiredReason('  '));
  assert.equal(requiredReason('  后台调整  '), '后台调整');
});
