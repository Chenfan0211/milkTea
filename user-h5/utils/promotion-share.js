const { request, unwrap } = require('./request');
const referrer = require('./referrer');

const STORAGE_KEY = 'milkTea:promotion:pending-invite';
const MALL_SHARE_ROUTES = new Set(['packageMall/pages/home/home', 'packageMall/pages/product-detail/product-detail']);
const activeBindings = new Map();
const profiles = new Map();
const fallbackPending = new Map();

function currentUserId() {
  const auth = require('./auth');
  return auth.isLoggedIn() ? String(auth.getUserId() || '') : '';
}

function validCode(value) {
  const code = String(value || '').trim();
  return /^[A-Za-z0-9_-]{1,32}$/.test(code) ? code : '';
}

function inviteFromOptions(options) {
  if (!options) return '';
  const direct = validCode(options.inviteCode);
  if (direct) return direct;
  try {
    const scene = decodeURIComponent(String(options.scene || ''));
    return validCode(scene.replace(/^inviteCode=/, ''));
  } catch (error) {
    return '';
  }
}

function pendingKey(userId) {
  return userId ? `${STORAGE_KEY}:${userId}` : STORAGE_KEY;
}

function readPending(key) {
  let stored;
  try {
    stored = fallbackPending.has(key) ? fallbackPending.get(key) : wx.getStorageSync(key);
  } catch (error) {
    return [];
  }
  // 兼容之前仅存单个邀请码的版本；后续有效扫描按到达顺序等待确认。
  const values = Array.isArray(stored) ? stored : [stored];
  return [...new Set(values.map(validCode).filter(Boolean))];
}

function writePending(key, codes) {
  try {
    if (codes.length) wx.setStorageSync(key, codes);
    else wx.removeStorageSync(key);
    fallbackPending.delete(key);
  } catch (error) {
    fallbackPending.set(key, codes);
  }
}

function isMallShareRoute(route) {
  return MALL_SHARE_ROUTES.has(String(route || '').replace(/^\//, ''));
}

function capture(options) {
  const code = inviteFromOptions(options);
  const userId = currentUserId();
  const key = pendingKey(userId);
  const pending = readPending(key);
  // 注册推荐归属需与首个待确认推广入口一致。扫码没有 referrerId 时，
  // 清除更早的普通分享推荐人，后来的分享卡片也不能覆盖该推广入口。
  if (!userId && !pending.length) {
    if (code) referrer.clear();
    referrer.captureFromOptions(options);
  }
  if (code) {
    if (!pending.includes(code)) writePending(key, pending.concat(code));
  }
  return retryPending();
}

function captureEntry(options) {
  // 唤醒小程序时，即使没有新邀请参数也重试当前账号之前未确认的关系。
  return capture(options && options.query);
}

function postBinding(code) {
  return request({
    url: '/api/v1/app/promotion/bind',
    method: 'POST',
    data: { inviteCode: code },
    silentAuth: true,
    retryAuth: false
  });
}

async function bindWithSession(code, userId) {
  let result = await postBinding(code);
  if (result && (result.code === 8888 || result.code === 9999)) {
    if (currentUserId() !== userId) throw new Error('登录账号已变化');
    await require('./auth').ensureLogin(true);
    if (currentUserId() !== userId) throw new Error('登录账号已变化');
    result = await postBinding(code);
  }
  return result;
}

async function bindInviteCode(inviteCode) {
  const userId = currentUserId();
  if (!userId) throw new Error('请先登录');
  const result = await bindWithSession(inviteCode, userId);
  if (currentUserId() !== userId) throw new Error('登录账号已变化');
  return unwrap(result);
}

async function bindPending(key, userId) {
  while (currentUserId() === userId) {
    const code = readPending(key)[0];
    if (!code) return;
    const result = await bindWithSession(code, userId);
    if (currentUserId() !== userId) throw new Error('登录账号已变化');
    if (result && result.code === 400) {
      // 无效、自绑或循环的邀请码不占用锁粉资格；继续尝试后续已扫描的有效码。
      writePending(
        key,
        readPending(key).filter(candidate => candidate !== code)
      );
      continue;
    }
    if (result && result.code === 409) {
      writePending(key, []);
      return;
    }
    const profile = unwrap(result);
    if (!profile || profile.parentUserId == null) throw new Error('邀请归属响应异常');
    // 由服务端确认的既有/首次锁粉关系生效后，其他扫描均无需再提交。
    writePending(key, []);
    if (profile.inviteCode) profiles.set(userId, profile);
    return;
  }
  throw new Error('登录账号已变化');
}

async function confirmPending() {
  const userId = currentUserId();
  if (!userId) {
    if (readPending(STORAGE_KEY).length) throw new Error('请登录后确认邀请归属');
    return;
  }
  // 注册推荐只供未注册用户请求时使用，确认当前已有真实会话后及时清除，
  // 避免已有账号的静默登录、登出或切换账号污染下一次注册。
  referrer.clear();
  const key = pendingKey(userId);
  const guestCodes = readPending(STORAGE_KEY);
  if (guestCodes.length) {
    writePending(key, [...new Set(readPending(key).concat(guestCodes))]);
    writePending(STORAGE_KEY, []);
  }
  if (!readPending(key).length) return;
  let task = activeBindings.get(key);
  if (!task) {
    task = bindPending(key, userId).finally(() => activeBindings.delete(key));
    activeBindings.set(key, task);
  }
  try {
    await task;
  } catch (error) {
    throw new Error('暂时无法确认邀请归属，请重试');
  }
  if (currentUserId() !== userId) throw new Error('登录账号已变化，请重试');
}

function retryPending() {
  return confirmPending().catch(() => {});
}

function cachedProfile() {
  return profiles.get(currentUserId()) || null;
}

function fetchProfile() {
  const userId = currentUserId();
  if (!userId) return Promise.reject(new Error('请先登录'));
  return retryPending()
    .then(() => request({ url: '/api/v1/app/promotion/profile', silentAuth: true }))
    .then(unwrap)
    .then(profile => {
      if (currentUserId() !== userId) throw new Error('登录账号已变化');
      if (!profile || !validCode(profile.inviteCode)) throw new Error('推广资料异常');
      profiles.set(userId, profile);
      return profile;
    });
}

module.exports = {
  currentUserId,
  inviteFromOptions,
  isMallShareRoute,
  capture,
  captureEntry,
  bindInviteCode,
  confirmPending,
  retryPending,
  cachedProfile,
  fetchProfile
};
