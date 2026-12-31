const { request, unwrap } = require('./request');
const auth = require('./auth');
const promotionShare = require('./promotion-share');

const PREFIX = '/api/v1/app/promotion';
const FINANCE = `${PREFIX}/finance`;
const LEVEL_NAMES = { TOURIST: '游客', VIP: 'VIP', AMBASSADOR: '推广大使', PRINCIPAL: '主理人' };
const STATUS_NAMES = {
  PAID: '已支付',
  UNPAID: '待支付',
  PENDING: '处理中',
  APPLIED: '待审核',
  PROCESSING: '出款处理中',
  APPROVED: '审核通过',
  REJECTED: '审核拒绝',
  FAILED: '失败',
  SUCCESS: '已完成',
  COMPLETED: '已完成',
  SETTLED: '本地已结算',
  ADJUSTMENT_PENDING: '待退款冲正',
  CANCELED: '已取消',
  CANCELLED: '已取消',
  REFUNDING: '退款处理中',
  REFUNDED: '已退款'
};
const FLOW_NAMES = {
  PROMOTION_COMMISSION: '商城佣金',
  PROMOTION_REGION: '区域奖励',
  PROMOTION_DIVIDEND: '每日分红',
  MALL_COMMISSION: '商城佣金',
  COMMISSION: '商城佣金',
  REGION_REWARD: '区域奖励',
  DIVIDEND: '每日分红',
  MALL_REGION_REWARD: '区域奖励',
  MALL_DIVIDEND: '每日分红',
  WITHDRAWAL: '提现',
  WITHDRAW: '提现',
  REFUND: '退款冲正'
};

function get(url, data) {
  return request({ url, data }).then(unwrap);
}
function post(url, data) {
  return request({ url, method: 'POST', data }).then(unwrap);
}
function fenText(value) {
  return (Number(value || 0) / 100).toFixed(2);
}
function levelName(level) {
  return (
    LEVEL_NAMES[level] ||
    {
      COUNTY: '县级合伙人',
      DISTRICT: '区级合伙人',
      CITY: '市级合伙人',
      PROVINCE: '省级合伙人',
      PARTNER_COUNTY: '县级合伙人',
      PARTNER_DISTRICT: '区级合伙人',
      PARTNER_CITY: '市级合伙人',
      PARTNER_PROVINCE: '省级合伙人',
      PROMOTER_AMBASSADOR: '推广大使',
      PROMOTER_PRINCIPAL: '主理人'
    }[level] ||
    level ||
    '游客'
  );
}
function statusName(status) {
  return STATUS_NAMES[String(status || '').toUpperCase()] || status || '';
}
function fundingName(status) {
  return (
    { AVAILABLE: '已确认资金渠道', PENDING_CHANNEL: '待渠道清算', RETURN_PENDING: '待渠道退回' }[status] || status || ''
  );
}
function flowName(flow) {
  return FLOW_NAMES[flow.bizType] || FLOW_NAMES[flow.type] || flow.remark || flow.type || '资金流水';
}
function requestId(prefix) {
  return `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`;
}
function parseAmount(text) {
  const raw = String(text || '').trim();
  if (!/^\d+(?:\.\d{1,2})?$/.test(raw)) return 0;
  const parts = raw.split('.');
  const amount = Number(parts[0]) * 100 + Number((parts[1] || '').padEnd(2, '0'));
  return Number.isSafeInteger(amount) && amount > 0 ? amount : 0;
}
function pendingKey() {
  return `milkTea:promotion:upgrade:${auth.getUserId() || ''}`;
}
function readPendingOrder() {
  return wx.getStorageSync(pendingKey()) || null;
}
function savePendingOrder(order) {
  if (order) wx.setStorageSync(pendingKey(), order);
  else wx.removeStorageSync(pendingKey());
}
function prepay(orderNo) {
  return post('/api/v1/app/payments/promotion/prepay', { orderNo });
}
function orderDetail(orderNo) {
  return get(`${PREFIX}/orders/${encodeURIComponent(orderNo)}`);
}
function isPaid(order) {
  return String((order && order.payStatus) || '').toUpperCase() === 'PAID';
}
function isClosed(order) {
  return [order && order.status, order && order.payStatus].some(value =>
    ['REFUNDED', 'CANCELED', 'CANCELLED', 'CLOSED'].includes(String(value || '').toUpperCase())
  );
}
function pollOrder(orderNo, attempt = 1) {
  return orderDetail(orderNo).then(order => {
    if (isPaid(order) || isClosed(order) || attempt >= 8) return order;
    return new Promise(resolve => setTimeout(resolve, 1200)).then(() => pollOrder(orderNo, attempt + 1));
  });
}
function launchPayment(order) {
  const orderNo = order && order.orderNo;
  if (!orderNo) return Promise.reject(new Error('开通订单号缺失'));
  return prepay(orderNo).then(result => {
    const params = result && (result.params || result);
    if (!params || !params.timeStamp) return pollOrder(orderNo);
    return new Promise((resolve, reject) =>
      wx.requestPayment({
        timeStamp: String(params.timeStamp),
        nonceStr: params.nonceStr,
        package: params.package,
        signType: params.signType,
        paySign: params.paySign,
        success: resolve,
        fail: reject
      })
    ).then(
      () => pollOrder(orderNo),
      () => orderDetail(orderNo)
    );
  });
}

function paymentSubject(subjectId) {
  return get(`${FINANCE}/summary`).then(summary => {
    if (!summary || !summary.subjectId || String(summary.subjectId) !== String(subjectId || '')) {
      throw new Error('无权操作该个人收益账户');
    }
    return { id: summary.subjectId, label: '个人收益' };
  });
}

module.exports = {
  paymentSubject,
  fenText,
  levelName,
  statusName,
  fundingName,
  flowName,
  requestId,
  parseAmount,
  isPaid,
  isClosed,
  readPendingOrder,
  savePendingOrder,
  orderDetail,
  launchPayment,
  tiers: () => get(`${PREFIX}/tiers`),
  fans: (current = 1, size = 20) => get(`${PREFIX}/fans`, { current, size }),
  qrcode: () => get(`${PREFIX}/qrcode`),
  bind: inviteCode => promotionShare.bindInviteCode(inviteCode),
  orders: (current = 1, size = 20) => get(`${PREFIX}/orders`, { current, size }),
  refund: (orderNo, reason) => post('/api/v1/app/payments/promotion/refund', { orderNo, reason }),
  cancel: orderNo => post('/api/v1/app/payments/promotion/cancel', { orderNo }),
  upgrade: (level, clientRequestId) => post(`${PREFIX}/upgrade`, { level, payChannel: 'WXPAY', clientRequestId }),
  summary: () => get(`${FINANCE}/summary`),
  flows: (current = 1, size = 20) => get(`${FINANCE}/flows`, { current, size }),
  dividends: (current = 1, size = 20) => get(`${FINANCE}/dividends`, { current, size }),
  withdrawals: (current = 1, size = 20) => get(`${FINANCE}/withdrawals`, { current, size }),
  withdraw: data => post(`${FINANCE}/withdraw`, data)
};
