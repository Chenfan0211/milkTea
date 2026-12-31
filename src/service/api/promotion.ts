import { request } from '../request';
import type { CrudPage } from './crud';

const base = '/api/v1/admin/promotion';

export interface PromotionQuery {
  current: number;
  size: number;
  search?: string;
}

export interface PromotionUser {
  userId: number;
  nickName?: string;
  phone?: string;
  promoterLevel: string;
  inviteCode?: string;
  ownerSubjectId?: number;
  partnerTiers?: string[];
  storeTiers?: string[];
}

export interface PromotionFan {
  fanUserId: number;
  parentUserId: number;
  fanNickName?: string;
  parentNickName?: string;
  bindTime?: string;
  source?: string;
}

export interface PromotionFanLog {
  fanUserId: number;
  oldParentUserId?: number;
  parentUserId: number;
  source?: string;
  operator?: string | number;
  reason?: string;
  createTime?: string;
}

export interface PromotionLevelLog {
  userId: number;
  oldLevel?: string;
  newLevel: string;
  source?: string;
  orderNo?: string;
  operator?: string | number;
  reason?: string;
  createTime?: string;
}

export interface PromotionRuleValues {
  firstRateBps: number;
  repeatRateBps: number;
  regionReward: number;
  dividendRateBps: number;
  platformMinBps: number;
  price: number;
  discountBps: number;
}

export interface PromotionRule extends PromotionRuleValues {
  identity: string;
  name: string;
  ruleVersion: number | string;
}

export interface PromotionRuleLog {
  ruleVersion: number | string;
  oldValue?: string;
  newValue?: string;
  operator?: string | number;
  createTime?: string;
}

export interface PromotionStore {
  subjectId: number;
  name: string;
  identity?: string;
  boundUserId?: number;
}

export interface PromotionPartner {
  userId: number;
  nickName?: string;
  phone?: string;
  identities: string[];
}

export interface PromotionPurchase {
  orderNo: string;
  userId: number;
  nickName?: string;
  phone?: string;
  previousLevel: string;
  targetLevel: string;
  amount: number;
  payStatus: string;
  payChannel?: string;
  transactionId?: string;
  refundable?: boolean;
  createTime?: string;
  paidAt?: string;
  refundNo?: string;
  refundedAt?: string;
}

export interface PromotionAccount {
  channels?: { fundChannel: string; availableAmount: number; enabled: boolean }[];
  userId: number;
  subjectId: number;
  nickName?: string;
  availableBalance: number;
  withdrawableBalance?: number | null;
  pendingChannelAmount?: number | null;
  frozenBalance: number;
  totalIncome: number;
  totalWithdrawn: number;
}

export interface PromotionDividendDetail {
  id: number;
  userId: number;
  subjectId: number;
  tier: string;
  rateBps: number;
  performance: number;
  amount: number;
  originalAmount?: number;
  wxAmount?: number | null;
  yeepayAmount?: number | null;
  yeepayConfirmedAmount?: number | null;
  otherAmount?: number | null;
  pendingChannelAmount?: number | null;
  pendingReturnAmount?: number | null;
  fundingStatus?: 'AVAILABLE' | 'PENDING_CHANNEL' | 'RETURN_PENDING' | null;
}

export interface PromotionDividendFundRequest {
  id: number;
  detailId: number;
  requestNo: string;
  direction: string;
  amount: number;
  status: string;
  channelRef?: string | null;
  channelDetailNo?: string | null;
  originId?: number | null;
  debitFen?: number | null;
  creditFen?: number | null;
  feeFen?: number | null;
  feePosted?: boolean;
  feeError?: string | null;
  failureReason?: string | null;
  updateTime?: string;
}

export interface PromotionDividendAdjustment {
  id: number;
  userId: number;
  detail_id: number;
  previous_performance: number;
  performance: number;
  previous_amount: number;
  amount: number;
  change_amount: number;
  create_time: string;
}

export interface PromotionDividend {
  id: number;
  statDate: string;
  paidAmount: number;
  platformAmount: number;
  baseAmount: number;
  totalAmount: number;
  status: string;
  createTime?: string;
  details?: PromotionDividendDetail[];
  adjustments?: PromotionDividendAdjustment[];
  fundRequests?: PromotionDividendFundRequest[];
}

async function page<T>(path: string, params: PromotionQuery): Promise<CrudPage<T>> {
  const { data, error } = await request<CrudPage<T>>({ url: `${base}/${path}`, method: 'get', params });
  if (error) throw error;
  if (!data) throw new Error('推广管理数据加载失败');
  return data;
}

async function update(path: string, payload: unknown) {
  const { error } = await request({ url: `${base}/${path}`, method: 'put', data: payload });
  if (error) throw error;
}

export const fetchPromotionUsers = (params: PromotionQuery) => page<PromotionUser>('users', params);
export const fetchPromotionFans = (params: PromotionQuery) => page<PromotionFan>('fans', params);
export const fetchPromotionRules = (params: PromotionQuery) => page<PromotionRule>('rules', params);
export const fetchPromotionStores = (params: PromotionQuery) => page<PromotionStore>('stores', params);
export const fetchPromotionPartners = (params: PromotionQuery) => page<PromotionPartner>('partners', params);
export const fetchPromotionPurchases = (params: PromotionQuery) => page<PromotionPurchase>('orders', params);
export const fetchPromotionAccounts = (params: PromotionQuery) => page<PromotionAccount>('finance/accounts', params);
export const fetchPromotionDividends = (params: PromotionQuery) => page<PromotionDividend>('finance/dividends', params);
export const fetchPromotionFanLogs = (fanUserId: number, params: PromotionQuery) =>
  page<PromotionFanLog>(`fans/${fanUserId}/logs`, params);
export const fetchPromotionLevelLogs = (userId: number, params: PromotionQuery) =>
  page<PromotionLevelLog>(`users/${userId}/logs`, params);
export const fetchPromotionRuleLogs = (identity: string, params: PromotionQuery) =>
  page<PromotionRuleLog>(`rules/${encodeURIComponent(identity)}/logs`, params);

export const updatePromotionLevel = (userId: number, level: string, reason: string) =>
  update(`users/${userId}/level`, { level, reason });

export const rebindPromotionFan = (fanUserId: number, parentUserId: number, reason: string) =>
  update(`fans/${fanUserId}/rebind`, { parentUserId, reason });

export const updatePromotionRule = (identity: string, values: PromotionRuleValues) =>
  update(`rules/${encodeURIComponent(identity)}`, values);

export const updatePromotionStoreTier = (subjectId: number, identity: string) =>
  update(`stores/${subjectId}/tier`, { identity });

export const updatePromotionPartnerTiers = (userId: number, identities: string[]) =>
  update(`partners/${userId}/tiers`, { identities });

export async function fetchPromotionDividendDetail(id: number): Promise<PromotionDividend> {
  const { data, error } = await request<PromotionDividend>({ url: `${base}/finance/dividends/${id}`, method: 'get' });
  if (error) throw error;
  if (!data) throw new Error('分红明细加载失败');
  return data;
}
