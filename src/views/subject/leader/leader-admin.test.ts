import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { generatedRoutes } from '../../../router/elegant/routes';
import { payChannelLabel, renderTag } from '../../_shared/render';

const read = (path: string) => readFileSync(new URL(path, import.meta.url), 'utf8');

test('推广管理复用历史菜单路由及运营角色权限', () => {
  const subject = generatedRoutes.find(route => route.name === 'subject');
  const leader = subject?.children?.find(route => route.name === 'subject_leader');
  assert.equal(leader?.path, '/subject/leader');
  assert.deepEqual(leader?.meta?.roles, ['R_SUPER', 'R_OPERATION']);
  assert.equal(leader?.meta?.title, '推广管理');
  const migration = read('../../../../server/src/main/resources/db/migration/V105__subject_leader_menu.sql');
  assert.match(migration, /'subject_leader'[\s\S]*?p\.code = 'subject'/);
  assert.match(migration, /WHERE r\.code = 'R_OPERATION'/);
});

test('推广管理提供真实规则、档位和直属归属的操作，历史团长为只读', () => {
  const page = read('./index.vue');
  assert.match(page, /await updatePromotionLevel\(/);
  assert.match(page, /await rebindPromotionFan\(/);
  assert.match(page, /await updatePromotionRule\(/);
  assert.match(page, /await updatePromotionStoreTier\(/);
  assert.match(page, /await updatePromotionPartnerTiers\(/);
  assert.match(page, /fetchUserLeaders\(\{[^}]*leaderUserId/);
  assert.doesNotMatch(page, /await (createLeader|assignUserLeader|removeLeader)\(/);
});

test('直属粉丝的历史迁移来源在归属列表及日志中显示中文', () => {
  const page = read('./index.vue');
  assert.match(page, /LEGACY_LEADER:\s*'历史团长'/);
  assert.match(page, /LEGACY_REFERRER:\s*'历史注册邀请'/);
  assert.match(page, /LEGACY_REFERRAL:\s*'历史邀请记录'/);
});

test('推广购买单的实际易宝渠道显示中文', () => {
  assert.equal(payChannelLabel('YEEPAY'), '易宝支付');
  assert.equal(payChannelLabel('WXPAY'), '微信支付');
});

test('推广购买单的后台取消状态显示中文', () => {
  const cancelled = renderTag('payStatus', {})({ payStatus: 'CANCELLED' });
  const slots = cancelled.children as { default: () => string };
  assert.equal(slots.default(), '已取消');
});

test('财务管理保留单独的权限入口与真实收益、分红接口', () => {
  const finance = generatedRoutes.find(route => route.name === 'finance');
  const account = finance?.children?.find(route => route.name === 'finance_account');
  assert.deepEqual(account?.meta?.roles, ['R_SUPER', 'R_FINANCE']);
  const page = read('../../finance/account/index.vue');
  assert.match(page, /tab="个人收益账户"/);
  assert.match(page, /tab="每日分红"/);
  const api = read('../../../service/api/promotion.ts');
  assert.match(api, /finance\/accounts/);
  assert.match(api, /finance\/dividends\/\$\{id\}/);
});
