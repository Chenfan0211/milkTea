import type { PromotionRule } from '@/service/api/promotion';

const identityLabels: Record<string, string> = {
  STORE_IN_STORE: '店中店',
  STORE_STANDARD: '标准店 / 移动店 / 综合店',
  PARTNER_COUNTY: '县级合伙人',
  PARTNER_DISTRICT: '区级合伙人',
  PARTNER_CITY: '市级合伙人',
  PARTNER_PROVINCE: '省级合伙人',
  TOURIST: '游客',
  VIP: 'VIP',
  AMBASSADOR: '推广大使',
  PRINCIPAL: '主理人',
  NONE: '无归属'
};

export function identityLabel(identity?: string | null) {
  return identity ? (identityLabels[identity] ?? identity) : '未配置';
}

function options(codes: string[]) {
  return codes.map(value => ({ value, label: identityLabel(value) }));
}

export const levelOptions = options(['TOURIST', 'VIP', 'AMBASSADOR', 'PRINCIPAL']);
export const storeTierOptions = options(['STORE_IN_STORE', 'STORE_STANDARD']);
export const partnerTierOptions = options(['PARTNER_COUNTY', 'PARTNER_DISTRICT', 'PARTNER_CITY', 'PARTNER_PROVINCE']);

export function identityList(values?: string[]) {
  return values?.map(identityLabel).join('、') || '—';
}

export function formatRate(bps?: number | null) {
  return bps == null ? '—' : `${(Number(bps) / 100).toFixed(2)}%`;
}

/** 人民币元和百分数皆保留至两位小数，统一转成后端整数单位。 */
export function hundredths(value: unknown, label: string, max?: number) {
  if (value == null || value === '') throw new Error(`请输入${label}`);
  const number = Number(value);
  const result = Math.round(number * 100);
  if (
    !Number.isFinite(number) ||
    number < 0 ||
    !Number.isSafeInteger(result) ||
    Math.abs(number * 100 - result) > 1e-6
  ) {
    throw new Error(`${label}必须是非负且最多两位小数的数值`);
  }
  if (max != null && result > max) throw new Error(`${label}不能超过${max / 100}`);
  return result;
}

export function positiveId(value: unknown, label: string) {
  const number = Number(value);
  if (!Number.isSafeInteger(number) || number < 1) throw new Error(`请输入有效的${label}`);
  return number;
}

export function requiredReason(value: unknown) {
  const text = String(value ?? '').trim();
  if (!text) throw new Error('请填写操作原因');
  return text;
}

/** 仅供运营规则试算使用。实际发放由后端结算服务决定。 */
export function calculatePromotionSplit(paid: number, cost: number, rules: PromotionRule[], firstOrder: boolean) {
  if (![paid, cost].every(value => Number.isSafeInteger(value) && value >= 0)) {
    throw new Error('请输入有效的实付和供货成本');
  }
  if (!rules.length) throw new Error('请选择实际归属身份或无归属');
  const platformMinBps = Math.max(...rules.map(rule => rule.platformMinBps));
  const commissionRateBps = Math.max(...rules.map(rule => (firstOrder ? rule.firstRateBps : rule.repeatRateBps)));
  const nominalReward = Math.max(...rules.map(rule => rule.regionReward));
  const minimum = Number((BigInt(paid) * BigInt(platformMinBps) + 9999n) / 10000n);
  const nominalCommission = Number((BigInt(paid) * BigInt(commissionRateBps)) / 10000n);
  const budget = Math.max(0, paid - cost - minimum);
  const regionReward = Math.min(nominalReward, budget);
  const commission = Math.min(nominalCommission, budget - regionReward);
  return {
    paid,
    cost,
    minimum,
    commissionRateBps,
    nominalCommission,
    nominalReward,
    commission,
    regionReward,
    platform: paid - cost - commission - regionReward,
    orderable: paid - cost >= minimum
  };
}
