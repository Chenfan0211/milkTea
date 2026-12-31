const { resolveAssetUrl } = require('./asset-url');
const config = require('../config');
const { request, unwrap, readToken } = require('./request');

/**
 * 小程序端统一接口层。
 *
 * 阶段 C 假数据清理后的约定：
 * - 业务数据全部来自后端接口，本文件不再内置本地假数据回退；
 * - 页面只调用本文件函数，不直接 require data/mock；
 * - 金额：后端统一返回「分」，本层负责转换为页面需要的「元」。
 */

/** 分 -> 元（保留一位小数） */
function fenToYuan(fen) {
  const value = Number(fen) || 0;
  return Math.round(value / 10) / 10;
}

// ============================================================
// 门店 / 菜单 / 商品
// ============================================================

/** 门店列表（App 端） */
function fetchStores() {
  return request({ url: '/api/v1/app/stores', method: 'GET' }).then(unwrap);
}

/**
 * 菜单（tab -> group -> category -> products）。
 *
 * 传入门店主体 ID 时，后端按 product_store 过滤掉「本店未上架」的商品，
 * 使门店选品下架后点单页实时生效。
 */
function fetchMenu(storeSubjectId) {
  return request({
    url: '/api/v1/app/menu',
    method: 'GET',
    data: storeSubjectId ? { storeSubjectId } : {}
  }).then(unwrap);
}

/** 商品详情 */
function fetchProductDetail(productId) {
  return request({ url: `/api/v1/app/products/${productId}`, method: 'GET' }).then(unwrap);
}

// ============================================================
// 商城 / 地址
// ============================================================
function fetchMallCategories() {
  return request({ url: '/api/v1/app/mall/categories', method: 'GET' }).then(unwrap);
}

function fetchMallProducts(options = {}) {
  const data = { page: options.page || 1, size: options.size || 20 };
  if (options.categoryId) data.categoryId = options.categoryId;
  return request({ url: '/api/v1/app/mall/products', method: 'GET', data }).then(unwrap);
}

function fetchMallProductDetail(id) {
  return request({ url: `/api/v1/app/mall/products/${id}`, method: 'GET' }).then(unwrap);
}

function validateMallSkus(items) {
  const source = Array.isArray(items) ? items : [];
  const payload = source
    .map(item => {
      if (typeof item === 'number' || typeof item === 'string') {
        return { skuId: Number(item), quantity: 1 };
      }
      return {
        skuId: Number(item && (item.skuId || item.id)),
        quantity: Math.max(1, Number(item && item.quantity) || 1)
      };
    })
    .filter(item => Number.isFinite(item.skuId));
  return request({
    url: '/api/v1/app/mall/skus/validate',
    method: 'POST',
    data: { items: payload }
  }).then(unwrap);
}

function fetchAddresses() {
  return request({ url: '/api/v1/app/addresses', method: 'GET' }).then(unwrap);
}

function createAddress(data) {
  return request({ url: '/api/v1/app/addresses', method: 'POST', data }).then(unwrap);
}

function updateAddress(id, data) {
  return request({ url: `/api/v1/app/addresses/${id}`, method: 'PUT', data }).then(unwrap);
}

function deleteAddress(id) {
  return request({ url: `/api/v1/app/addresses/${id}`, method: 'DELETE' }).then(unwrap);
}

function setDefaultAddress(id) {
  return request({ url: `/api/v1/app/addresses/${id}/default`, method: 'PUT' }).then(unwrap);
}

/**
 * 商城结算确认（需登录）：返回当前用户最终成交单价、库存与应付合计。
 * 页面展示与下单前校验统一使用该接口，避免客户端自行叠加佣金。
 */
function quoteMallCheckout(items) {
  return request({
    url: '/api/v1/app/mall/checkout/quote',
    method: 'POST',
    data: { items }
  }).then(unwrap);
}

function createMallOrder(data) {
  return request({ url: '/api/v1/app/mall/orders', method: 'POST', data }).then(unwrap);
}

function createAfterSale(orderNo, data) {
  return request({
    url: `/api/v1/app/mall/orders/${orderNo}/after-sales`,
    method: 'POST',
    data
  }).then(unwrap);
}

function fetchOrderAfterSales(orderNo) {
  return request({
    url: `/api/v1/app/mall/orders/${orderNo}/after-sales`,
    method: 'GET'
  }).then(unwrap);
}

function fetchAfterSales(page = 1, size = 20) {
  return request({
    url: '/api/v1/app/mall/after-sales',
    method: 'GET',
    data: { page, size }
  }).then(unwrap);
}

function fetchAfterSaleDetail(afterSaleNo) {
  return request({
    url: `/api/v1/app/mall/after-sales/${afterSaleNo}`,
    method: 'GET'
  }).then(unwrap);
}

function submitReturnTracking(afterSaleNo, carrier, trackingNo) {
  return request({
    url: `/api/v1/app/mall/after-sales/${afterSaleNo}/return-tracking`,
    method: 'POST',
    data: { carrier, trackingNo }
  }).then(unwrap);
}

function confirmMallReceipt(orderNo) {
  return request({ url: `/api/v1/app/orders/${orderNo}/confirm-receipt`, method: 'POST' }).then(unwrap);
}

// ============================================================
// 地理位置（服务端代理腾讯位置服务）
// ============================================================
//
// 小程序端不持有腾讯 Key/SK：只传坐标，由服务端带签名调用腾讯接口。
// 未配置密钥时服务端返回空结果，前端需自行回落到直线距离估算。

/**
 * 逆地址解析：经纬度 -> 地址。
 * @param {number} latitude 纬度
 * @param {number} longitude 经度
 * @returns {Promise<{address?:string, formattedAddress?:string, city?:string}>}
 */
function fetchReverseGeocode(latitude, longitude) {
  return request({
    url: '/api/v1/app/geo/regeo',
    method: 'POST',
    data: { latitude, longitude }
  }).then(unwrap);
}

/**
 * 真实驾车距离：用户位置 -> 多个门店。
 * @param {number} latitude 用户纬度
 * @param {number} longitude 用户经度
 * @param {Array<{latitude:number, longitude:number}>} stores 门店坐标列表
 * @returns {Promise<Array<{index:number, distanceKm:number, durationMinutes:number}>>}
 */
function fetchStoreDistances(latitude, longitude, stores) {
  const destinations = (stores || [])
    .filter(store => store && store.latitude && store.longitude)
    .map(store => `${store.latitude},${store.longitude}`);
  if (!destinations.length) return Promise.resolve([]);
  return request({
    url: '/api/v1/app/geo/distance',
    method: 'POST',
    data: { latitude, longitude, destinations }
  })
    .then(unwrap)
    .then(result => (result && result.items) || []);
}

// ============================================================
// 订单 / 支付 / 核销
// ============================================================

/**
 * 创建订单。
 * @param {{storeSubjectId:number, mealType:string, remark?:string,
 *          items:Array<{productId:string, quantity:number, spec?:string}>}} payload
 */
function createOrder(payload) {
  return request({ url: '/api/v1/app/orders', method: 'POST', data: payload }).then(unwrap);
}

/** 我的订单（分页）：后端返回 PageResult { records, current, size, total } */
/**
 * 我的订单（分页）：后端返回 PageResult { records, current, size, total }。
 * 支持可选的 startTime / endTime 下单时间范围（yyyy-MM-dd HH:mm:ss），
 * 供「今日订单 / 历史订单」页签按自然日口径过滤，避免跨午夜误判。
 */
function fetchOrders(page = 1, size = 20, options = {}) {
  const data = { page, size };
  if (options.startTime) data.startTime = options.startTime;
  if (options.endTime) data.endTime = options.endTime;
  if (options.category) data.category = options.category;
  if (options.status) data.status = options.status;
  return request({ url: '/api/v1/app/orders', method: 'GET', data }).then(unwrap);
}

/** 订单详情 */
function fetchOrderDetail(orderNo) {
  return request({ url: `/api/v1/app/orders/${orderNo}`, method: 'GET' }).then(unwrap);
}

/**
 * 取消订单（用户主动）。
 *
 * 后端按订单状态分流：未支付 -> 直接关闭；已支付待核销 -> 整单退款原路退回。
 * 必须在服务端执行，前端不再本地改状态，避免「界面已取消、后端仍是待核销」的数据不一致。
 */
function cancelOrder(orderNo) {
  return request({ url: `/api/v1/app/orders/${orderNo}/cancel`, method: 'POST' }).then(unwrap);
}

/**
 * 发起支付。
 *
 * 支付通道由后端 app.pay.channel 决定：
 * - mock：下单即置为已支付；
 * - wxpay：返回小程序唤起收银台参数，最终以微信回调为准。
 * 前端不感知通道差异，也不在客户端判断支付结果。
 */
function payOrder(orderNo, amount, channel) {
  return request({
    url: `/api/v1/app/orders/${orderNo}/pay`,
    method: 'POST',
    data: { channel: channel || 'MOCK', amount, idempotentKey: `mini-${orderNo}` }
  }).then(unwrap);
}

/**
 * 储值余额支付点单订单（同步扣款）。
 *
 * 与 payOrder 的区别：
 * - payOrder 是「向三方发起支付」，返回收银台参数，订单状态不变；
 * - 本接口是「余额直接扣款」，同步把订单置为已支付，返回订单视图。
 *
 * 金额由服务端按订单实付取值，前端不传金额 —— 传了也可被篡改。
 * 余额不足时后端返回业务错误，前端据此提示用户充值。
 *
 * @param {string} orderNo 订单号
 * @returns {Promise<object>} 支付完成后的订单
 */
function payOrderByBalance(orderNo) {
  return request({ url: `/api/v1/app/orders/${orderNo}/pay-by-balance`, method: 'POST' }).then(unwrap);
}

/**
 * 支付回调 —— 不供小程序调用。
 *
 * 安全说明：该接口要求 HMAC 签名（orderNo + transactionId + timestamp，
 * 密钥仅服务端持有），属「服务端到服务端」接口，由支付通道/网关调用。
 * 小程序端无法也不应构造签名，因此这里不提供调用方法。
 */

// ============================================================
// 用户 / 会员
// ============================================================

function fetchUserProfile() {
  return request({ url: '/api/v1/app/auth/me', method: 'GET' }).then(unwrap);
}

/** 当前用户邀请注册人数（分享有礼页「已邀请 N 人」） */
function fetchReferralCount() {
  return request({ url: '/api/v1/app/auth/referrals/count', method: 'GET' }).then(unwrap);
}

/** 分享有礼奖励配置（公开接口，金额展示以后台配置为准） */
function fetchReferralConfig() {
  return request({ url: '/api/v1/app/referral-config', method: 'GET' }).then(unwrap);
}

// ============================================================
// 优惠券
// ============================================================

function fetchCoupons() {
  return request({ url: '/api/v1/app/coupons', method: 'GET' }).then(unwrap);
}

/**
 * 我的优惠券。
 * userId 仅为兼容路径，实际归属以 JWT 为准。
 */
function fetchUserCoupons(status) {
  return request({
    url: '/api/v1/app/users/0/coupons',
    method: 'GET',
    data: status ? { status } : {}
  }).then(unwrap);
}

function receiveCoupon(couponId) {
  return request({ url: `/api/v1/app/users/0/coupons/${couponId}/receive`, method: 'POST' }).then(unwrap);
}

// ============================================================
// 储值 / 礼品卡
// ============================================================

function fetchStoredValuePackages() {
  return request({ url: '/api/v1/app/stored-value/packages', method: 'GET' }).then(unwrap);
}

/**
 * 创建储值订单（待支付）。
 *
 * 注意：本接口只建单，**不入账**。余额入账由微信支付回调驱动，
 * 前端拿到订单号后需调起收银台，再轮询 {@link fetchStoredValueOrder} 确认结果。
 */
function createStoredValueOrder(packageId, storeSubjectId) {
  const params = [`packageId=${encodeURIComponent(packageId)}`];
  if (storeSubjectId != null && storeSubjectId !== '') {
    params.push(`storeSubjectId=${encodeURIComponent(storeSubjectId)}`);
  }
  return request({
    url: `/api/v1/app/stored-value/orders?${params.join('&')}`,
    method: 'POST'
  }).then(unwrap);
}

/** 储值订单详情：支付后主动查单，以服务端状态为准 */
function fetchStoredValueOrder(orderNo) {
  return request({ url: `/api/v1/app/stored-value/orders/${orderNo}`, method: 'GET' }).then(unwrap);
}

/**
 * 取消未支付储值订单（用户主动）。
 *
 * 后端只允许取消 UNPAID 订单，已支付订单返回业务错误。
 */
function cancelStoredValueOrder(orderNo) {
  return request({
    url: `/api/v1/app/stored-value/orders/${encodeURIComponent(orderNo)}/cancel`,
    method: 'POST'
  }).then(unwrap);
}

/**
 * 储值支付：发起微信支付统一下单，返回小程序唤起收银台所需参数。
 *
 * @param {string} orderNo 储值订单号
 * @returns {Promise<{prepayId:string, params:object}>}
 */
function prepayStoredValue(orderNo) {
  return request({
    url: '/api/v1/app/payments/stored-value/prepay',
    method: 'POST',
    data: { orderNo }
  }).then(unwrap);
}

/** 我的储值流水（充值 + 消费/退款，分页）：后端返回 PageResult */
function fetchStoredValueRecords(page = 1, size = 20) {
  return request({ url: '/api/v1/app/stored-value/records', method: 'GET', data: { page, size } }).then(unwrap);
}
/** 我的储值订单（分页）：后端返回 PageResult */
function fetchStoredValueOrders(page = 1, size = 20) {
  return request({ url: '/api/v1/app/stored-value/orders', method: 'GET', data: { page, size } }).then(unwrap);
}

function fetchGiftCardDenominations() {
  return request({ url: '/api/v1/app/gift-cards/denominations', method: 'GET' }).then(unwrap);
}

function purchaseGiftCard(denominationId) {
  return request({
    url: '/api/v1/app/gift-cards/purchase',
    method: 'POST',
    data: { denominationId }
  }).then(unwrap);
}

function fetchMyGiftCards() {
  return request({ url: '/api/v1/app/gift-cards', method: 'GET' }).then(unwrap);
}

/** 我的礼品卡订单（分页）：后端返回 PageResult */
function fetchGiftCardOrders(page = 1, size = 20) {
  return request({ url: '/api/v1/app/gift-cards/orders', method: 'GET', data: { page, size } }).then(unwrap);
}

/** 按订单号查询礼品卡订单，支付结果以此接口返回的 payStatus 为准 */
function fetchGiftCardOrder(orderNo) {
  return request({
    url: `/api/v1/app/gift-cards/orders/${encodeURIComponent(orderNo)}`,
    method: 'GET'
  }).then(unwrap);
}

/** 发起礼品卡微信支付统一下单，返回小程序收银台参数 */
function prepayGiftCard(orderNo) {
  return request({
    url: '/api/v1/app/payments/gift-card/prepay',
    method: 'POST',
    data: { orderNo }
  }).then(unwrap);
}

/** 申请礼品卡微信原路全额退款 */
function refundGiftCard(orderNo, reason) {
  return request({
    url: '/api/v1/app/payments/gift-card/refund',
    method: 'POST',
    data: { orderNo, reason: reason || '用户申请退款' }
  }).then(unwrap);
}

/**
 * 核销礼品卡 / 兑换订单（按订单号）。
 *
 * 用于「我的订单」扫码核销与门店核销兑换自提码：
 * 后端会校验归属（订单必须属于当前登录用户）与支付状态，
 * 重复核销会被拒绝，因此前端不再本地自行判定核销结果。
 */
function verifyGiftCardOrder(orderNo) {
  return request({
    url: '/api/v1/app/gift-cards/verify',
    method: 'POST',
    data: { orderNo }
  }).then(unwrap);
}

/** 取消未支付礼品卡订单 */
function cancelGiftCardOrder(orderNo) {
  return request({
    url: `/api/v1/app/gift-cards/orders/${encodeURIComponent(orderNo)}/cancel`,
    method: 'POST'
  }).then(unwrap);
}

// ============================================================
// 积分（时光值）
// ============================================================

function fetchPointsCategories() {
  return request({ url: '/api/v1/app/points/categories', method: 'GET' }).then(unwrap);
}

function fetchPointsProducts(category) {
  return request({
    url: '/api/v1/app/points/products',
    method: 'GET',
    data: category ? { category } : {}
  }).then(unwrap);
}

function fetchPointsRules() {
  return request({ url: '/api/v1/app/points/rules', method: 'GET' }).then(unwrap);
}

function fetchPointsRecords() {
  return request({ url: '/api/v1/app/points/records', method: 'GET' }).then(unwrap);
}

function fetchSigninDates() {
  return request({ url: '/api/v1/app/points/signin-dates', method: 'GET' }).then(unwrap);
}

function signIn(storeSubjectId) {
  const query =
    storeSubjectId != null && storeSubjectId !== '' ? `?storeSubjectId=${encodeURIComponent(storeSubjectId)}` : '';
  return request({ url: `/api/v1/app/points/signin${query}`, method: 'POST' }).then(unwrap);
}

function exchangePointsProduct(productId, quantity = 1) {
  return request({
    url: '/api/v1/app/points/exchange',
    method: 'POST',
    data: { productId, quantity }
  }).then(unwrap);
}

function fetchExchangeOrders() {
  return request({ url: '/api/v1/app/points/exchange-orders', method: 'GET' }).then(unwrap);
}

// ============================================================
// 经营角色
// ============================================================

/** 当前登录用户的经营角色与绑定主体（经营角色的唯一数据来源） */
function fetchMyRoles() {
  return request({ url: '/api/v1/app/roles/mine', method: 'GET' }).then(unwrap);
}

/** 提交经营角色申请 */
function applyBusinessRole(roleType, form) {
  return request({
    url: '/api/v1/app/roles/apply',
    method: 'POST',
    data: Object.assign({ roleType }, form || {})
  }).then(unwrap);
}

/** 我的角色申请记录 */
function fetchRoleApplications() {
  return request({ url: '/api/v1/app/roles/applications', method: 'GET' }).then(unwrap);
}

/** 门店核销记录（按主体） */
function fetchStoreVerifyRecords(subjectId) {
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/verify-records`,
    method: 'GET'
  }).then(unwrap);
}

/**
 * 门店选品分页列表。
 *
 * 基础数据 = 平台已上架商品；listed=true 表示本店已上架（product_store 有记录）。
 * 筛选（关键词 / 分类 / 上架状态）全部由后端下推，保证 total 准确。
 */
function fetchStoreProducts(subjectId, params) {
  const query = Object.assign({}, params || {});
  const data = {};
  ['current', 'size', 'keyword', 'categoryId', 'listed'].forEach(key => {
    const value = query[key];
    if (value !== undefined && value !== null && value !== '') data[key] = value;
  });
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/products`,
    method: 'GET',
    data
  }).then(unwrap);
}

/**
 * 门店选品详情（只读）。
 *
 * 返回商品完整展示字段 + 门店维度状态（listed）。
 * 只读接口：上下架请使用 updateStoreListing / updateStoreListingBatch。
 */
function fetchStoreProductDetail(subjectId, productId) {
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/products/${productId}`,
    method: 'GET'
  }).then(unwrap);
}

/** 门店商品单条上架 / 下架 */
function updateStoreListing(subjectId, productId, listed) {
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/products/${productId}/listing`,
    method: 'PUT',
    data: { listed }
  }).then(unwrap);
}

/** 门店商品批量上架 / 下架 */
function updateStoreListingBatch(subjectId, productIds, listed) {
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/products/listing`,
    method: 'PUT',
    data: { productIds, listed }
  }).then(unwrap);
}

/** 门店待核销池（按主体） */
function fetchStoreVerifyPool(subjectId) {
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/verify-pool`,
    method: 'GET'
  }).then(unwrap);
}

/**
 * 门店设备清单（只读）。
 *
 * 只返回「当前绑定在本店名下」的设备；台账维护（新增 / 绑定 / 解绑）在运营后台，
 * 小程序侧不提供写操作。越权由后端校验：调用者不是该门店经营者时返回 403。
 */
function fetchStoreDevices(subjectId, params) {
  const query = Object.assign({}, params || {});
  const data = {};
  ['current', 'size'].forEach(key => {
    const value = query[key];
    if (value !== undefined && value !== null && value !== '') data[key] = value;
  });
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/devices`,
    method: 'GET',
    data
  }).then(unwrap);
}

/** 门店设备概览：{ total, online }（在线数不能只数当前页，由后端聚合） */
function fetchStoreDeviceSummary(subjectId) {
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/devices/summary`,
    method: 'GET'
  }).then(unwrap);
}

/**
 * 门店冲泡记录（只读，按写入时刻归属门店过滤，含已解绑设备的历史记录）。
 *
 * @param {object} params current / size / keyword（多字段模糊搜索）/ deviceSn（编码精确筛选，兼容保留）
 *                      / from / to（yyyy-MM-dd，均含当天）
 */
function fetchStoreBrewRecords(subjectId, params) {
  const query = Object.assign({}, params || {});
  const data = {};
  ['current', 'size', 'keyword', 'deviceSn', 'from', 'to'].forEach(key => {
    const value = query[key];
    if (value !== undefined && value !== null && value !== '') data[key] = value;
  });
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/brew-records`,
    method: 'GET',
    data
  }).then(unwrap);
}

/**
 * 执行门店核销（扫码 / 输码）。
 *
 * 核销是资金相关写操作：后端会校验「当前登录用户确实经营该门店」
 * （越权返回 403），并按订单状态机拒绝重复核销 / 未支付订单。
 *
 * @param {number|string} subjectId 门店主体 ID
 * @param {string} code 取餐码或订单号
 * @param {{operator?:string, device?:string}} meta 可选：操作人 / 设备标识
 */

/**
 * 执行兑换核销（扫码 / 输码核销自提码）。
 *
 * 兑换单（ExchangeOrder）归属营销域，自提码不绑定门店；本接口仍按门店归属
 * 校验调用者是否为门店经营角色，核销结果写 verify_record(type=EXCHANGE)
 * 并由营销域异步把兑换单置 VERIFIED。
 */
function verifyStoreExchange(subjectId, code) {
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/verify-exchange`,
    method: 'POST',
    data: { code, type: 'EXCHANGE' }
  }).then(unwrap);
}
function verifyStoreOrder(subjectId, code, meta) {
  return request({
    url: `/api/v1/app/workbench/store/${subjectId}/verify`,
    method: 'POST',
    data: Object.assign({ code, type: 'ORDER' }, meta || {})
  }).then(unwrap);
}

// ============================================================
// 会员等级
// ============================================================

function fetchMemberLevels() {
  return request({ url: '/api/v1/app/member-levels', method: 'GET' }).then(unwrap);
}

// @mini-release:tongueHealth:start
// ============================================================
// 舌象体质检测
// ============================================================

/**
 * 上传舌照并执行体质检测。
 * wx.uploadFile 不经过 request.js，需要显式携带登录 token。
 */
function detectTongue(options) {
  const opts = options || {};
  return new Promise((resolve, reject) => {
    if (!opts.filePath) {
      reject(new Error('请先选择舌象照片'));
      return;
    }
    if (typeof wx === 'undefined' || !wx.uploadFile) {
      reject(new Error('当前环境不支持图片上传'));
      return;
    }
    const token = readToken();
    wx.uploadFile({
      url: (config.BASE_URL || '') + '/api/v1/app/tongue/detections',
      filePath: opts.filePath,
      name: 'image',
      formData: {
        age: String(opts.age),
        sex: String(opts.sex || '')
      },
      header: token ? { Authorization: 'Bearer ' + token } : {},
      timeout: 75000,
      success(res) {
        let body = null;
        try {
          body = JSON.parse((res && res.data) || '');
        } catch (error) {
          reject(new Error('检测服务返回格式异常'));
          return;
        }
        try {
          resolve(unwrap(body));
        } catch (error) {
          reject(error);
        }
      },
      fail() {
        reject(new Error('舌象上传失败，请检查网络后重试'));
      }
    });
  });
}

function fetchTongueReports() {
  return request({ url: '/api/v1/app/tongue/reports', method: 'GET' }).then(unwrap);
}

function fetchTongueReport(id) {
  return request({ url: `/api/v1/app/tongue/reports/${id}`, method: 'GET' }).then(unwrap);
}

function refreshTongueReport(id) {
  return request({ url: `/api/v1/app/tongue/reports/${id}/refresh`, method: 'POST' }).then(unwrap);
}

function deleteTongueReport(id) {
  return request({ url: `/api/v1/app/tongue/reports/${id}`, method: 'DELETE' }).then(unwrap);
}

/**
 * 下载鉴权舌照，返回小程序可直接展示的临时文件路径。
 * image 组件不支持自定义 Authorization，因此必须先 downloadFile。
 */
function downloadTongueImage(id) {
  return new Promise((resolve, reject) => {
    if (typeof wx === 'undefined' || !wx.downloadFile) {
      reject(new Error('当前环境不支持图片下载'));
      return;
    }
    const token = readToken();
    wx.downloadFile({
      url: (config.BASE_URL || '') + `/api/v1/app/tongue/reports/${id}/image`,
      header: token ? { Authorization: 'Bearer ' + token } : {},
      timeout: 30000,
      success(res) {
        if (res && res.statusCode === 200 && res.tempFilePath) {
          resolve(res.tempFilePath);
          return;
        }
        reject(new Error('舌照读取失败'));
      },
      fail() {
        reject(new Error('舌照读取失败'));
      }
    });
  });
}
// @mini-release:tongueHealth:end

// ============================================================
// 角色工作台（P1）
// ============================================================

function fetchWorkbenchOverview(subjectId) {
  return request({ url: `/api/v1/app/workbench/subject/${subjectId}/overview`, method: 'GET' }).then(unwrap);
}

function fetchWorkbenchFlows(subjectId) {
  return request({ url: `/api/v1/app/workbench/subject/${subjectId}/flows`, method: 'GET' }).then(unwrap);
}

function fetchWorkbenchSettlements(subjectId) {
  return request({ url: `/api/v1/app/workbench/subject/${subjectId}/settlements`, method: 'GET' }).then(unwrap);
}

function fetchStoreOrders(storeSubjectId) {
  return request({ url: `/api/v1/app/workbench/store/${storeSubjectId}/orders`, method: 'GET' }).then(unwrap);
}

function fetchChannelStores(channelSubjectId) {
  return request({ url: `/api/v1/app/workbench/channel/${channelSubjectId}/stores`, method: 'GET' }).then(unwrap);
}

function fetchChannelOrders(channelSubjectId) {
  return request({ url: `/api/v1/app/workbench/channel/${channelSubjectId}/orders`, method: 'GET' }).then(unwrap);
}

function fetchInvestorStores(investorSubjectId) {
  return request({ url: `/api/v1/app/workbench/investor/${investorSubjectId}/stores`, method: 'GET' }).then(unwrap);
}

function fetchInvestorCommission(investorSubjectId) {
  return request({ url: `/api/v1/app/workbench/investor/${investorSubjectId}/commission`, method: 'GET' }).then(unwrap);
}
// ============================================================
// 提现（P2）
// ============================================================

function fetchWithdrawRule() {
  return request({ url: '/api/v1/app/withdrawals/rule', method: 'GET' }).then(unwrap);
}

/**
 * 申请提现。
 *
 * 注意：后端该接口用 @RequestParam 接收参数（查询串形式），
 * 而非 JSON 请求体。若按 body 传参，服务端会因取不到 subjectId
 * 抛 MissingServletRequestParameterException（HTTP 500）。
 * 因此这里显式拼查询串，amount 单位为「分」。
 */
function applyWithdraw(subjectId, roleType, amount, fundChannel, clientRequestId) {
  const query =
    'subjectId=' +
    encodeURIComponent(subjectId) +
    '&roleType=' +
    encodeURIComponent(roleType) +
    '&amount=' +
    encodeURIComponent(amount) +
    (fundChannel ? `&fundChannel=${encodeURIComponent(fundChannel)}` : '') +
    (clientRequestId ? `&clientRequestId=${encodeURIComponent(clientRequestId)}` : '');
  return request({
    url: '/api/v1/app/withdrawals?' + query,
    method: 'POST'
  }).then(unwrap);
}

function fetchWithdrawalBalances(subjectId, roleType) {
  return request({ url: '/api/v1/app/withdrawals/balance', method: 'GET', data: { subjectId, roleType } }).then(unwrap);
}

function fetchWithdrawals(subjectId, current = 1, size = 100) {
  return request({ url: '/api/v1/app/withdrawals', method: 'GET', data: { subjectId, current, size } }).then(unwrap);
}

// ============================================================
// 商户入驻 / 结算卡（易宝）
// ============================================================

/** 查询入驻状态与签署地址 */
function fetchOnboardStatus(subjectId) {
  return request({
    url: '/api/v1/app/merchant/onboard?subjectId=' + encodeURIComponent(subjectId),
    method: 'GET'
  }).then(unwrap);
}

/** 提交入驻申请（含证件号与手机号，服务端加密入库） */
function submitMerchantOnboard(subjectId, form) {
  return request({
    url: '/api/v1/app/merchant/onboard?subjectId=' + encodeURIComponent(subjectId),
    method: 'POST',
    data: form
  }).then(unwrap);
}

/** 主动刷新入驻进度（补偿回调丢失） */
function refreshOnboardStatus(subjectId) {
  return request({
    url: '/api/v1/app/merchant/onboard/refresh?subjectId=' + encodeURIComponent(subjectId),
    method: 'POST'
  }).then(unwrap);
}

/** 告知服务端「已在易宝页面完成签署」 */
function markOnboardSigned(subjectId) {
  return request({
    url: '/api/v1/app/merchant/onboard/signed?subjectId=' + encodeURIComponent(subjectId),
    method: 'POST'
  }).then(unwrap);
}

/** 结算卡列表（卡号仅返回掩码） */
function fetchSettleCards(subjectId) {
  return request({
    url: '/api/v1/app/payout-accounts?subjectId=' + encodeURIComponent(subjectId),
    method: 'GET'
  }).then(unwrap);
}

/** 绑定结算卡（明文卡号由服务端加密入库） */
function bindSettleCard(subjectId, payload) {
  return request({
    url: '/api/v1/app/payout-accounts?subjectId=' + encodeURIComponent(subjectId),
    method: 'POST',
    data: payload
  }).then(unwrap);
}

/** 设为默认结算卡 */
function setDefaultSettleCard(subjectId, accountId) {
  return request({
    url:
      '/api/v1/app/payout-accounts/' +
      encodeURIComponent(accountId) +
      '/default?subjectId=' +
      encodeURIComponent(subjectId),
    method: 'POST'
  }).then(unwrap);
}

// ============================================================
// 登录（微信）
// ============================================================

const auth = require('./auth');

/** 微信登录：wx.login -> code -> token（登录入口，不携带 token） */
function wxLogin() {
  return auth.ensureLogin();
}

/**
 * 当前登录用户资料。
 *
 * force=true 强制绕过 5 分钟本地缓存、直接查后端；
 * 修改昵称/头像等资料后返回「我的」页必须传 true，
 * 否则会读到旧缓存，表现为「改了资料页面不更新」。
 */
function fetchMe(force) {
  return auth.fetchMe(force);
}

/** 上报定位（需登录） */
function reportLocation(location) {
  return auth.reportLocation(location);
}

/** 绑定手机号 */
function bindPhone(encryptedData, iv) {
  return auth.bindPhone(encryptedData, iv);
}

/** 更新头像昵称 */
function bindProfile(encryptedData, iv) {
  return auth.bindProfile(encryptedData, iv);
}

/** 发送短信验证码（降级方案） */
function sendSmsCode(phone) {
  return request({
    url: '/api/v1/app/auth/sms/send',
    method: 'POST',
    data: { phone }
  }).then(unwrap);
}

/** 校验验证码并绑定手机号（降级方案） */
function bindPhoneBySms(phone, code) {
  return request({
    url: '/api/v1/app/auth/sms/bind',
    method: 'POST',
    data: { phone, code }
  }).then(res => {
    const data = unwrap(res);
    const current = auth.getCachedUser() || {};
    auth.saveSession(Object.assign({}, current, { phone: data.phone }));
    return data;
  });
}

/** 更新昵称（新版 input type=nickname） */
function updateNickName(nickName) {
  return request({
    url: '/api/v1/app/auth/nickname',
    method: 'POST',
    data: { nickName }
  }).then(unwrap);
}

/**
 * 更新个人资料基础字段（姓名 / 性别 / 生日 / 详细地址）。
 *
 * 一次事务提交多字段，避免逐个接口出现「部分成功」的中间态。
 * 生日必填且填写后不可修改（服务端硬校验）。
 */
function updateProfileFields(fields) {
  return request({
    url: '/api/v1/app/auth/profile-fields',
    method: 'POST',
    data: Object.assign({}, fields || {})
  }).then(unwrap);
}

/** 更新头像（新版 chooseAvatar） */
function updateAvatar(avatar) {
  return request({
    url: '/api/v1/app/auth/avatar',
    method: 'POST',
    data: { avatar }
  }).then(unwrap);
}

// ============================================================
// 运营配置（后台可编辑，避免发版）
// ============================================================

/** 首页配置：快捷入口 + 点单活动 */
function fetchHomeConfig() {
  return request({ url: '/api/v1/app/config/home', method: 'GET' }).then(unwrap);
}

/** 我的页配置：功能宫格 */
function fetchProfileConfig() {
  return request({ url: '/api/v1/app/config/profile', method: 'GET' }).then(unwrap);
}

/** 线上商城配置：独立轮播 */
function fetchMallConfig() {
  return request({ url: '/api/v1/app/config/mall', method: 'GET' }).then(unwrap);
}

/** 城市列表 */
function fetchCities() {
  return request({ url: '/api/v1/app/config/cities', method: 'GET' }).then(unwrap);
}

/** 签到规则与奖励 */
function fetchSigninConfig() {
  return request({ url: '/api/v1/app/config/signin', method: 'GET' }).then(unwrap);
}

/** 通用配置读取（按 key） */
function fetchConfig(key, options = {}) {
  return request({
    url: `/api/v1/app/config/${key}`,
    method: 'GET',
    timeout: Number(options.timeout) > 0 ? Number(options.timeout) : 8000
  }).then(unwrap);
}

module.exports = {
  fenToYuan,
  fetchHomeConfig,
  fetchProfileConfig,
  fetchMallConfig,
  fetchCities,
  fetchSigninConfig,
  fetchConfig,
  sendSmsCode,
  bindPhoneBySms,
  updateNickName,
  updateProfileFields,
  updateAvatar,
  wxLogin,
  fetchMe,
  reportLocation,
  bindPhone,
  bindProfile,
  fetchStores,
  fetchMenu,
  fetchProductDetail,
  fetchMallCategories,
  fetchMallProducts,
  fetchMallProductDetail,
  validateMallSkus,
  fetchAddresses,
  createAddress,
  updateAddress,
  deleteAddress,
  setDefaultAddress,
  createMallOrder,
  quoteMallCheckout,
  createAfterSale,
  fetchOrderAfterSales,
  fetchAfterSales,
  fetchAfterSaleDetail,
  submitReturnTracking,
  confirmMallReceipt,
  createOrder,
  fetchOrders,
  fetchOrderDetail,
  cancelOrder,
  payOrder,
  payOrderByBalance,
  fetchUserProfile,
  fetchReferralCount,
  fetchReferralConfig,
  fetchCoupons,
  fetchUserCoupons,
  receiveCoupon,
  fetchStoredValuePackages,
  createStoredValueOrder,
  fetchStoredValueOrder,
  prepayStoredValue,
  fetchStoredValueOrders,
  fetchStoredValueRecords,
  cancelStoredValueOrder,
  fetchGiftCardDenominations,
  purchaseGiftCard,
  fetchMyGiftCards,
  fetchGiftCardOrders,
  fetchGiftCardOrder,
  prepayGiftCard,
  refundGiftCard,
  cancelGiftCardOrder,
  verifyGiftCardOrder,
  fetchPointsCategories,
  fetchPointsProducts,
  fetchPointsRules,
  fetchPointsRecords,
  fetchSigninDates,
  signIn,
  exchangePointsProduct,
  fetchExchangeOrders,
  fetchMyRoles,
  applyBusinessRole,
  fetchRoleApplications,
  fetchStoreVerifyRecords,
  fetchStoreVerifyPool,
  fetchStoreDevices,
  fetchStoreDeviceSummary,
  fetchStoreBrewRecords,
  fetchStoreProducts,
  fetchStoreProductDetail,
  updateStoreListing,
  updateStoreListingBatch,
  verifyStoreOrder,
  verifyStoreExchange,
  fetchMemberLevels,
  // @mini-release:tongueHealth:start
  detectTongue,
  // @mini-release:tongueHealth:end
  resolveAssetUrl,
  // @mini-release:tongueHealth:start
  fetchTongueReports,
  fetchTongueReport,
  refreshTongueReport,
  deleteTongueReport,
  downloadTongueImage,
  // @mini-release:tongueHealth:end
  fetchWorkbenchOverview,
  fetchWorkbenchFlows,
  fetchWorkbenchSettlements,
  fetchStoreOrders,
  fetchChannelStores,
  fetchChannelOrders,
  fetchInvestorStores,
  fetchInvestorCommission,
  fetchWithdrawRule,
  applyWithdraw,
  fetchWithdrawalBalances,
  fetchWithdrawals,
  fetchOnboardStatus,
  submitMerchantOnboard,
  refreshOnboardStatus,
  markOnboardSigned,
  fetchSettleCards,
  bindSettleCard,
  setDefaultSettleCard,
  fetchReverseGeocode,
  fetchStoreDistances
};
