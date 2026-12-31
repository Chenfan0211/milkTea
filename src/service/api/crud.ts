import { request } from '../request';
import { compressAdminImage } from '@/utils/image-compression';

/**
 * 后台通用 CRUD 客户端。
 *
 * 对应后端 /api/v1/admin/crud/{resource}，资源白名单由后端 CrudRegistry 维护。
 * 注意：底层 request 为 flatRequest，成功返回 { data, error: null }、失败 { data: null, error }，
 * 这里统一解包为「成功返回数据 / 失败抛异常」，便于 store 用 try/catch 处理。
 */

export interface CrudPage<T = any> {
  records: T[];
  current: number;
  size: number;
  total: number;
}

/** 解包 flatRequest 结果 */
function unwrap<T>(result: any): T {
  // flatRequest 返回 { data, error, response }（成功时 error 为 null）
  if (result && typeof result === 'object' && 'error' in result) {
    if (result.error) {
      throw result.error;
    }
    return result.data as T;
  }
  return result as T;
}

/** 分页查询 */
export async function crudPage<T = any>(resource: string, params?: Record<string, any>): Promise<CrudPage<T>> {
  const res = await request<CrudPage<T>>({ url: `/api/v1/admin/crud/${resource}`, method: 'get', params });
  return unwrap<CrudPage<T>>(res);
}

/** 详情 */
export async function crudDetail<T = any>(resource: string, id: number): Promise<T> {
  const res = await request<T>({ url: `/api/v1/admin/crud/${resource}/${id}`, method: 'get' });
  return unwrap<T>(res);
}

/** 新增 */
export async function crudCreate<T = any>(resource: string, data: Record<string, any>): Promise<T> {
  const res = await request<T>({ url: `/api/v1/admin/crud/${resource}`, method: 'post', data });
  return unwrap<T>(res);
}

/** 更新 */
export async function crudUpdate<T = any>(resource: string, id: number, data: Record<string, any>): Promise<T> {
  const res = await request<T>({ url: `/api/v1/admin/crud/${resource}/${id}`, method: 'put', data });
  return unwrap<T>(res);
}

/** 删除（后端为逻辑删除） */
export async function crudDelete(resource: string, id: number): Promise<void> {
  const res = await request<void>({ url: `/api/v1/admin/crud/${resource}/${id}`, method: 'delete' });
  return unwrap<void>(res);
}

/** 支持的资源清单（自检用） */
export async function crudResources(): Promise<string[]> {
  const res = await request<string[]>({ url: '/api/v1/admin/crud/meta/resources', method: 'get' });
  return unwrap<string[]>(res);
}

// ---------------- 主体绑定关系 ----------------

export async function bindInvestor(storeSubjectId: number, investorSubjectId: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/subject/binding/store/${storeSubjectId}/investor/${investorSubjectId}`,
    method: 'post'
  });
  return unwrap<void>(res);
}

export async function unbindInvestor(storeSubjectId: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/subject/binding/store/${storeSubjectId}/investor`,
    method: 'delete'
  });
  return unwrap<void>(res);
}

export async function bindChannelStore(channelSubjectId: number, storeSubjectId: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/subject/binding/channel/${channelSubjectId}/store/${storeSubjectId}`,
    method: 'post'
  });
  return unwrap<void>(res);
}

export async function unbindChannelStore(channelSubjectId: number, storeSubjectId: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/subject/binding/channel/${channelSubjectId}/store/${storeSubjectId}`,
    method: 'delete'
  });
  return unwrap<void>(res);
}

export async function bindSubjectUser(subjectId: number, userId: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/subject/binding/subject/${subjectId}/user/${userId}`,
    method: 'post'
  });
  return unwrap<void>(res);
}

export async function unbindSubjectUser(subjectId: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/subject/binding/subject/${subjectId}/user`,
    method: 'delete'
  });
  return unwrap<void>(res);
}

export async function bindUserRole(userId: number, roleCode: string, subjectId: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/subject/binding/user/${userId}/role/${roleCode}/subject/${subjectId}`,
    method: 'post'
  });
  return unwrap<void>(res);
}

export async function unbindUserRole(userId: number, roleCode: string, subjectId: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/subject/binding/user/${userId}/role/${roleCode}/subject/${subjectId}`,
    method: 'delete'
  });
  return unwrap<void>(res);
}

export async function createLeader(userId: number, name?: string): Promise<Record<string, any>> {
  const res = await request<Record<string, any>>({
    url: '/api/v1/admin/subject/leaders',
    method: 'post',
    data: { userId, name }
  });
  return unwrap<Record<string, any>>(res);
}

export async function removeLeader(subjectId: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/subject/leaders/${subjectId}`,
    method: 'delete'
  });
  return unwrap<void>(res);
}

interface LeaderDeactivationPreview {
  boundUserCount: number;
  pendingOrderCount: number;
  pendingSettlementAmount: number;
}

export async function fetchLeaderDeactivationPreview(subjectId: number): Promise<LeaderDeactivationPreview> {
  const res = await request<LeaderDeactivationPreview>({
    url: `/api/v1/admin/subject/leaders/${subjectId}/deactivate-preview`,
    method: 'get'
  });
  return unwrap<LeaderDeactivationPreview>(res);
}

export async function fetchLeaders(params?: any): Promise<Api.Common.PaginatingQueryRecord<any>> {
  const res = await request<any>({ url: '/api/v1/admin/subject/leaders', method: 'get', params });
  return unwrap<Api.Common.PaginatingQueryRecord<any>>(res);
}

export async function assignUserLeader(userId: number, leaderUserId: number): Promise<Record<string, any>> {
  const res = await request<Record<string, any>>({
    url: '/api/v1/admin/user-leader',
    method: 'post',
    data: { userId, leaderUserId }
  });
  return unwrap<Record<string, any>>(res);
}

export async function removeUserLeader(userId: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/user-leader/${userId}`,
    method: 'delete'
  });
  return unwrap<void>(res);
}

export async function fetchUserLeaders(params?: any): Promise<Api.Common.PaginatingQueryRecord<any>> {
  const res = await request<any>({ url: '/api/v1/admin/user-leader', method: 'get', params });
  return unwrap<Api.Common.PaginatingQueryRecord<any>>(res);
}
export async function reviewRoleApplication(
  id: number,
  approve: boolean,
  reason?: string,
  subjectId?: number
): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/subject/binding/application/${id}/review`,
    method: 'post',
    params: { approve, reason, subjectId }
  });
  return unwrap<void>(res);
}

export async function fetchRoleApplications(status?: string): Promise<any[]> {
  const res = await request<any[]>({
    url: '/api/v1/admin/subject/binding/applications',
    method: 'get',
    params: status ? { status } : {}
  });
  return unwrap<any[]>(res);
}

export async function fetchSubjectSummary(): Promise<Record<string, number>> {
  const res = await request<Record<string, number>>({
    url: '/api/v1/admin/subject/binding/summary',
    method: 'get'
  });
  return unwrap<Record<string, number>>(res);
}

export async function fetchSubjectsByType(type: string): Promise<any[]> {
  const res = await request<any[]>({
    url: `/api/v1/admin/subject/binding/list/${type}`,
    method: 'get'
  });
  return unwrap<any[]>(res);
}

// ---------------- 营销配置特殊动作 ----------------

/** 启用/停用分账规则（后端保证全局范围有且仅有一条启用） */
export async function toggleSplitRule(id: number, enabled: boolean): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/marketing/config/split-rule/${id}/toggle`,
    method: 'post',
    params: { enabled }
  });
  return unwrap<void>(res);
}

/** 读取签到规则 */
export async function fetchSigninRule(): Promise<Record<string, any>> {
  const res = await request<Record<string, any>>({
    url: '/api/v1/admin/marketing/config/signin-rule',
    method: 'get'
  });
  return unwrap<Record<string, any>>(res);
}

/** 保存签到规则 */
export async function saveSigninRule(payload: Record<string, any>): Promise<void> {
  const res = await request<void>({
    url: '/api/v1/admin/marketing/config/signin-rule',
    method: 'post',
    data: payload
  });
  return unwrap<void>(res);
}

/** 读取邀请配置 */
export async function fetchReferralConfig(): Promise<Record<string, any>> {
  const res = await request<Record<string, any>>({
    url: '/api/v1/admin/marketing/config/referral-config',
    method: 'get'
  });
  return unwrap<Record<string, any>>(res);
}

/** 保存邀请配置 */
export async function saveReferralConfigApi(payload: Record<string, any>): Promise<void> {
  const res = await request<void>({
    url: '/api/v1/admin/marketing/config/referral-config',
    method: 'post',
    data: payload
  });
  return unwrap<void>(res);
}

/** 后台代经营方发起提现（金额单位：分） */
export async function adminApplyWithdraw(
  userId: number,
  subjectId: number,
  roleType: string,
  amount: number,
  fundChannel?: string,
  clientRequestId?: string
): Promise<any> {
  const res = await request<any>({
    url: '/api/v1/admin/finance/withdrawals/apply',
    method: 'post',
    params: { userId, subjectId, roleType, amount, fundChannel, clientRequestId }
  });
  return unwrap<any>(res);
}

export interface WithdrawalChannel {
  fundChannel: string;
  availableAmount: number;
  enabled: boolean;
}
export async function fetchWithdrawalChannels(
  userId: number,
  subjectId: number,
  roleType: string
): Promise<WithdrawalChannel[]> {
  return unwrap(
    await request<WithdrawalChannel[]>({
      url: '/api/v1/admin/finance/withdrawals/balance',
      params: { userId, subjectId, roleType }
    })
  );
}

/** 提现审核（后台）：approve=true 通过，false 驳回 */
export async function reviewWithdraw(id: number, approve: boolean, reason?: string): Promise<any> {
  const res = await request<any>({
    url: `/api/v1/admin/finance/withdrawals/${id}/review`,
    method: 'post',
    params: { approve, reason }
  });
  return unwrap<any>(res);
}

/** 标记提现出款失败（后端自动解冻） */
export async function failWithdraw(id: number, reason?: string): Promise<any> {
  const res = await request<any>({
    url: `/api/v1/admin/finance/withdrawals/${id}/fail`,
    method: 'post',
    params: { reason }
  });
  return unwrap<any>(res);
}

// ---------------- 储值套餐 / 礼品卡（marketing-service 专用接口） ----------------

/** 储值套餐列表（含赠送券明细 + 使用说明） */
export async function fetchStoredValuePackages(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({
    url: '/api/v1/admin/marketing/config/stored-value-packages',
    method: 'get',
    params
  });
  return unwrap<CrudPage>(res);
}

/** 保存某储值套餐的赠送券（全量替换关联表） */
export async function saveStoredValueCoupons(packageId: number, coupons: any[]): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/marketing/config/stored-value/${packageId}/coupons`,
    method: 'put',
    data: coupons
  });
  return unwrap<void>(res);
}

/** 读取全局储值使用说明（所有套餐共用，存 app_config.stored_value_usage） */
export async function fetchStoredValueUsage(): Promise<string[]> {
  const res = await request<string[]>({
    url: '/api/v1/admin/marketing/config/stored-value/usage',
    method: 'get'
  });
  return unwrap<string[]>(res);
}

/** 保存全局储值使用说明（所有套餐共用一份） */
export async function saveStoredValueUsageGlobal(paragraphs: string[]): Promise<void> {
  const res = await request<void>({
    url: '/api/v1/admin/marketing/config/stored-value/usage',
    method: 'put',
    data: paragraphs
  });
  return unwrap<void>(res);
}

/** 储值套餐上架 / 下架（仅上架在小程序端展示） */
export async function setStoredValuePackageStatus(id: number, enabled: boolean): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/marketing/config/stored-value/${id}/status`,
    method: 'post',
    params: { enabled }
  });
  return unwrap<void>(res);
}

/** 删除储值套餐（仅「已下架」可删，后端强校验） */
export async function deleteStoredValuePackage(id: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/marketing/config/stored-value/${id}`,
    method: 'delete'
  });
  return unwrap<void>(res);
}

/** 礼品卡分组与卡面管理 */

export interface GiftCardGroup {
  code: string;
  name: string;
  sort: number;
}

export interface GiftCardDenomination {
  id: number;
  amount: number;
  salePrice: number;
  referenced: boolean;
  deleted: boolean;
}

export interface GiftCardFace {
  faceId: number;
  groupId: string;
  groupTitle: string;
  cardName: string;
  cardImage: string;
  sort: number;
  status: 'enabled' | 'disabled';
  denominations: GiftCardDenomination[];
}

export interface GiftCardFacePayload {
  groupId: string;
  cardName: string;
  cardImage: string;
  sort: number;
  denominations: { id?: number; amount: number; salePrice: number }[];
}

export interface AdminImageUploadResult {
  url: string;
  storedName: string;
  mimeType: string;
  size: number;
}

/** 兼容礼品卡既有调用，上传响应对所有管理员图片场景一致。 */
export type GiftImageUploadResult = AdminImageUploadResult;

/** 礼品卡「卡面」聚合列表（面额为分） */
export async function fetchGiftCardFaces(params?: Record<string, any>): Promise<CrudPage<GiftCardFace>> {
  const res = await request<CrudPage<GiftCardFace>>({
    url: '/api/v1/admin/marketing/config/gift-card-faces',
    method: 'get',
    params
  });
  return unwrap<CrudPage<GiftCardFace>>(res);
}

/** 礼品卡分组列表 */
export async function fetchGiftCardGroups(): Promise<GiftCardGroup[]> {
  const res = await request<GiftCardGroup[]>({
    url: '/api/v1/admin/marketing/config/gift-card-groups',
    method: 'get'
  });
  return unwrap<GiftCardGroup[]>(res);
}

/** 新增礼品卡分组 */
export async function createGiftCardGroup(payload: { name: string; sort: number }): Promise<void> {
  const res = await request<void>({
    url: '/api/v1/admin/marketing/config/gift-card-groups',
    method: 'post',
    data: payload
  });
  return unwrap<void>(res);
}

/** 更新礼品卡分组名称与排序 */
export async function updateGiftCardGroup(code: string, payload: { name: string; sort: number }): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/marketing/config/gift-card-groups/${encodeURIComponent(code)}`,
    method: 'put',
    data: payload
  });
  return unwrap<void>(res);
}

/** 删除礼品卡分组（有关联卡面时由后端拒绝） */
export async function deleteGiftCardGroup(code: string): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/marketing/config/gift-card-groups/${encodeURIComponent(code)}`,
    method: 'delete'
  });
  return unwrap<void>(res);
}

/** 新增礼品卡卡面及面额 */
export async function createGiftCardFace(payload: GiftCardFacePayload): Promise<GiftCardFace> {
  const res = await request<GiftCardFace>({
    url: '/api/v1/admin/marketing/config/gift-card-faces',
    method: 'post',
    data: payload
  });
  return unwrap<GiftCardFace>(res);
}

/** 更新礼品卡卡面及面额 */
export async function updateGiftCardFace(faceId: number, payload: GiftCardFacePayload): Promise<GiftCardFace> {
  const res = await request<GiftCardFace>({
    url: `/api/v1/admin/marketing/config/gift-card-faces/${faceId}`,
    method: 'put',
    data: payload
  });
  return unwrap<GiftCardFace>(res);
}

/** 上架/下架礼品卡卡面 */
export async function updateGiftCardFaceStatus(faceId: number, enabled: boolean): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/marketing/config/gift-card-faces/${faceId}/status`,
    method: 'post',
    params: { enabled }
  });
  return unwrap<void>(res);
}

/** 上传管理员图片，业务字段只保存服务端返回的真实 URL。 */
export async function uploadAdminImage(file: File): Promise<AdminImageUploadResult> {
  const uploadFile = await compressAdminImage(file);
  const data = new FormData();
  data.append('file', uploadFile);
  const res = await request<AdminImageUploadResult>({
    url: '/api/v1/files/images',
    method: 'post',
    data
  });
  return unwrap<AdminImageUploadResult>(res);
}

/** 上传礼品卡图片。 */
export async function uploadGiftCardImage(file: File): Promise<GiftImageUploadResult> {
  return uploadAdminImage(file);
}

/** 礼品卡订单列表（联表补齐卡种/面额/购买人，金额单位为分） */
export async function fetchAdminGiftCardOrders(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({
    url: '/api/v1/admin/marketing/gift-card-orders',
    method: 'get',
    params
  });
  return unwrap<CrudPage>(res);
}

/** 兑换记录列表（联表补齐用户昵称/商品名称，时光币为整数点数） */
export async function fetchAdminExchangeRecords(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({
    url: '/api/v1/admin/marketing/exchange-orders',
    method: 'get',
    params
  });
  return unwrap<CrudPage>(res);
}

// ---------------- 财务查询 ----------------

export async function fetchFinancePool(): Promise<any[]> {
  const res = await request<any[]>({ url: '/api/v1/admin/finance/pool', method: 'get' });
  return unwrap<any[]>(res);
}

export async function fetchFinanceFlows(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/finance/flows', method: 'get', params });
  return unwrap<CrudPage>(res);
}

export async function fetchFinanceSnapshots(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/finance/snapshots', method: 'get', params });
  return unwrap<CrudPage>(res);
}

export async function fetchFinanceReconcile(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/finance/reconcile', method: 'get', params });
  return unwrap<CrudPage>(res);
}

export async function fetchAccountsPage(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/finance/accounts/page', method: 'get', params });
  return unwrap<CrudPage>(res);
}

export async function freezeAccount(subjectId: number, amount: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/finance/accounts/${subjectId}/freeze`,
    method: 'post',
    params: { amount }
  });
  return unwrap<void>(res);
}

export async function unfreezeAccount(subjectId: number, amount: number): Promise<void> {
  const res = await request<void>({
    url: `/api/v1/admin/finance/accounts/${subjectId}/unfreeze`,
    method: 'post',
    params: { amount }
  });
  return unwrap<void>(res);
}

// ---------------- 经营者押金（退款兜底） ----------------

/**
 * 设定/调整押金（目标值语义）。
 *
 * <p>传「目标值」而非增量：运营的意图是「这个经营者应该有 500 元押金」，
 * 由后端算差额并写台账，避免运营自己算错。
 */
export async function setDeposit(subjectId: number, amount: number, reason?: string): Promise<any> {
  const res = await request<any>({
    url: `/api/v1/admin/finance/deposits/${subjectId}/set`,
    method: 'post',
    params: { amount, reason }
  });
  return unwrap<any>(res);
}

/** 查询押金余额与变动明细 */
export async function fetchDeposit(subjectId: number, limit = 50): Promise<any> {
  const res = await request<any>({
    url: '/api/v1/admin/finance/deposits',
    method: 'get',
    params: { subjectId, limit }
  });
  return unwrap<any>(res);
}

/** 押金列表（含可用/冻结/押金三列） */
export async function fetchDepositsPage(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({
    url: '/api/v1/admin/finance/deposits/page',
    method: 'get',
    params
  });
  return unwrap<CrudPage>(res);
}

// ---------------- 商户入驻（易宝） ----------------

/** 入驻列表 */
export async function fetchOnboards(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({
    url: '/api/v1/admin/subjects/onboards',
    method: 'get',
    params
  });
  return unwrap<CrudPage>(res);
}

/** 某主体的入驻资料（证件号与手机号返回掩码） */
export async function fetchOnboardMaterial(subjectId: number): Promise<any> {
  const res = await request<any>({
    url: '/api/v1/admin/subjects/onboards/material',
    method: 'get',
    params: { subjectId }
  });
  return unwrap<any>(res);
}

// ---------------- 交易查询 ----------------

export async function fetchPayments(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/trade/payments', method: 'get', params });
  return unwrap<CrudPage>(res);
}

export async function fetchRefunds(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/trade/refunds', method: 'get', params });
  return unwrap<CrudPage>(res);
}

export async function fetchVerifyRecordsPage(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/trade/verify-records/page', method: 'get', params });
  return unwrap<CrudPage>(res);
}

export async function fetchVerifyPoolPage(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/trade/verify-pool/page', method: 'get', params });
  return unwrap<CrudPage>(res);
}

/** 执行核销（ORDER / EXCHANGE） */
export async function executeVerifyApi(payload: Record<string, any>): Promise<any> {
  const res = await request<any>({ url: '/api/v1/admin/trade/verify', method: 'post', data: payload });
  return unwrap<any>(res);
}

/** 整单退款 */
export async function refundOrderApi(orderNo: string, reason?: string): Promise<any> {
  const res = await request<any>({
    url: '/api/v1/admin/trade/refund',
    method: 'post',
    params: { orderNo },
    data: { reason }
  });
  return unwrap<any>(res);
}

/** 重新退款：仅退款失败(FAILED)的单据可重试 */
export async function retryRefundApi(refundId: number): Promise<any> {
  const res = await request<any>({
    url: `/api/v1/admin/trade/refunds/${refundId}/retry`,
    method: 'post'
  });
  return unwrap<any>(res);
}

// ---------------- 授权 / 审计 ----------------

export async function fetchRolesPage(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/auth/roles', method: 'get', params });
  return unwrap<CrudPage>(res);
}

export async function fetchGrantsPage(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/auth/grants', method: 'get', params });
  return unwrap<CrudPage>(res);
}

export async function fetchWechatBindingsPage(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/auth/wechat', method: 'get', params });
  return unwrap<CrudPage>(res);
}

export async function fetchAuditLogs(params?: Record<string, any>): Promise<CrudPage> {
  const res = await request<CrudPage>({ url: '/api/v1/admin/auth/audit', method: 'get', params });
  return unwrap<CrudPage>(res);
}

// ---------------- 平台主体配置（AppID / AppSecret / 商户号） ----------------

/** 平台配置（AppSecret 永不回显，只返回是否已配置） */
export interface PlatformProfile {
  appId?: string | null;
  mchId?: string | null;
  secretConfigured?: boolean;
}

export async function fetchPlatformProfile(subjectId = 1): Promise<PlatformProfile> {
  const res = await request<PlatformProfile>({
    url: '/api/v1/admin/platform/profile',
    method: 'get',
    params: { subjectId }
  });
  return unwrap<PlatformProfile>(res);
}

export async function savePlatformProfile(payload: {
  subjectId?: number;
  appId?: string;
  /** 传空则保留旧值 */
  appSecret?: string;
  mchId?: string;
}): Promise<void> {
  const res = await request<void>({ url: '/api/v1/admin/platform/profile', method: 'put', data: payload });
  return unwrap<void>(res);
}

// ---------------- 易宝支付配置（appKey / 商编 / 私钥） ----------------

/**
 * 易宝配置的只读视图。
 *
 * <p><b>私钥永不回显</b>：后端只返回 {@code privateKeyConfigured} 布尔值，
 * 连密文都不返回。因此编辑时私钥输入框必须留空（留空表示不修改）。
 */
export interface YeepayConfig {
  appKey?: string | null;
  merchantNo?: string | null;
  platformMerchantNo?: string | null;
  yopPublicKey?: string | null;
  /** 私钥是否已配置（true 时界面显示「已配置」，不显示内容） */
  privateKeyConfigured?: boolean;
}

export async function fetchYeepayConfig(subjectId = 1): Promise<YeepayConfig> {
  const res = await request<YeepayConfig>({
    url: '/api/v1/admin/platform/yeepay',
    method: 'get',
    params: { subjectId }
  });
  return unwrap<YeepayConfig>(res);
}

/**
 * 保存易宝配置。
 *
 * <p><b>privateKey 不传 = 不修改</b>：运营只想改商编时不必重新粘贴私钥。
 * 这里刻意用「不传 undefined」而非传空串，与后端
 * {@code if (privateKey != null)} 的判定保持一致。
 *
 * <p>后端会用 {@code APP_SENSITIVE_KEY} 对该私钥做 AES-256-GCM 加密；
 * 未配置该环境变量时保存会被拒绝（见后端提示文案）。
 */
export async function saveYeepayConfig(payload: {
  subjectId?: number;
  appKey?: string;
  merchantNo?: string;
  platformMerchantNo?: string;
  /** 明文私钥；不传表示不修改。PEM 头尾可保留，后端会自动清洗 */
  privateKey?: string;
  yopPublicKey?: string;
}): Promise<YeepayConfig> {
  const res = await request<YeepayConfig>({ url: '/api/v1/admin/platform/yeepay', method: 'put', data: payload });
  return unwrap<YeepayConfig>(res);
}
