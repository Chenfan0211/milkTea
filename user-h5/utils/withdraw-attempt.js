// 同一主体、金额、资金渠道的未知提现请求跨页面保留同一客户端编号，直到服务端确认申请。
const KEY = 'milkTea:withdraw-attempts';
let memory = {};

function scopeKey(userId, subjectId, channel, amountFen) {
  if (!userId || !subjectId || !channel || !Number.isSafeInteger(amountFen) || amountFen <= 0) return '';
  return `${userId}:${subjectId}:${channel}:${amountFen}`;
}

function read() {
  try {
    return wx.getStorageSync(KEY) || memory;
  } catch (_) {
    return memory;
  }
}

function write(value) {
  memory = value;
  try {
    wx.setStorageSync(KEY, value);
  } catch (_) {
    /* 页面内仍复用编号 */
  }
}

function retainWithdrawalAttempt(userId, subjectId, channel, amountFen) {
  const scope = scopeKey(userId, subjectId, channel, amountFen);
  if (!scope) return null;
  const values = read();
  const id = values[scope] || `withdraw-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`;
  write({ ...values, [scope]: id });
  return { scope, id };
}

function completeWithdrawalAttempt(attempt) {
  const values = read();
  if (!attempt || values[attempt.scope] !== attempt.id) return;
  delete values[attempt.scope];
  write(values);
}

function parseWithdrawalFen(text) {
  const input = String(text == null ? '' : text).trim();
  if (!/^\d+(?:\.\d{1,2})?$/.test(input)) return 0;
  const parts = input.split('.');
  const fen = Number(parts[0]) * 100 + Number((parts[1] || '').padEnd(2, '0'));
  return Number.isSafeInteger(fen) && fen > 0 ? fen : 0;
}

module.exports = { retainWithdrawalAttempt, completeWithdrawalAttempt, parseWithdrawalFen };
