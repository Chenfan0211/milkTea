import assert from 'node:assert/strict';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const storage = {};
const writes = [];
const previews = [];
const saved = [];
const shared = [];
const copied = [];
globalThis.wx = {
  getStorageSync: key => storage[key] || '',
  setStorageSync: (key, value) => {
    storage[key] = value;
  },
  removeStorageSync: key => {
    delete storage[key];
  },
  env: { USER_DATA_PATH: '/wx-user' },
  getFileSystemManager: () => ({ writeFileSync: (...args) => writes.push(args) }),
  previewImage: options => previews.push(options),
  saveImageToPhotosAlbum: options => {
    saved.push(options);
    options.success();
  },
  showShareImageMenu: options => shared.push(options),
  setClipboardData: options => copied.push(options.data),
  showToast() {},
  showShareMenu() {},
  getWindowInfo: () => ({ statusBarHeight: 20 }),
  getMenuButtonBoundingClientRect: () => ({ height: 32, top: 26 })
};
globalThis.getApp = () => ({ globalData: {} });
const auth = require(path.join(root, 'utils/auth.js'));
const api = require(path.join(root, 'utils/promotion-api.js'));
const promotionShare = require(path.join(root, 'utils/promotion-share.js'));
let definition;
globalThis.Page = options => {
  definition = options;
};
function pageFrom(file) {
  require(path.join(root, file));
  return Object.assign({}, definition, {
    data: JSON.parse(JSON.stringify(definition.data)),
    setData(updates) {
      Object.assign(this.data, updates);
    }
  });
}
function login(id) {
  auth.saveSession({ userId: id, token: `token-${id}` });
}
function profileFor(id) {
  return { inviteCode: `CODE${id}`, fanCount: 5, todayCount: 2 };
}
function qrFor(id) {
  return { inviteCode: `CODE${id}`, imageBase64: `PNG${id}` };
}
promotionShare.fetchProfile = () => Promise.resolve(profileFor(auth.getUserId()));
const profile = pageFrom('pages/profile/profile.js');
const profileMarkup = fs.readFileSync(path.join(root, 'pages/profile/profile.wxml'), 'utf8');
assert.match(profileMarkup, /user-card__main[\s\S]*?src="{{promotionQr}}"/, '专属推广码必须出现在个人中心会员卡');
assert.match(
  profileMarkup,
  /data-tab="fans"[\s\S]*?我的粉丝[\s\S]*?promotionProfile\.fanCount/,
  '粉丝入口必须显示当前账号的统计数'
);

login('101');
api.qrcode = () => Promise.resolve(qrFor('101'));
await profile.refreshPromotion();
assert.equal(profile.data.promotionProfile.fanCount, 5);
assert.ok(profile.data.promotionQr.includes('101'));
assert.deepEqual(writes.at(-1).slice(1), ['PNG101', 'base64']);
profile.handlePromotionQrTap();
assert.equal(previews.at(-1).current, profile.data.promotionQr, '点击会员卡真实码打开大图');

// 当前账号 A 的迟到请求不能污染 B。即使网络层异常返回了 B 请求期间的 A 码也不得保存。
let resolveOld;
let requestedOld;
const oldStarted = new Promise(resolve => {
  requestedOld = resolve;
});
api.qrcode = () => {
  requestedOld();
  return new Promise(resolve => {
    resolveOld = resolve;
  });
};
const oldRefresh = profile.refreshPromotion();
await oldStarted;
login('202');
api.qrcode = () => Promise.resolve(qrFor('202'));
await profile.refreshPromotion();
resolveOld(qrFor('101'));
await oldRefresh;
assert.ok(profile.data.promotionQr.includes('202'));
assert.equal(profile.data.promotionQrError, '');
api.qrcode = () => Promise.resolve(qrFor('101'));
await profile.refreshPromotion();
assert.equal(profile.data.promotionQr, '');
assert.ok(profile.data.promotionQrError, '二维码身份不匹配时必须显示错误且允许重试');
api.qrcode = () => Promise.resolve(qrFor('202'));
await profile.handlePromotionQrTap();
assert.ok(profile.data.promotionQr.includes('202'), '错误态点击必须重试');
auth.clearSession();
await profile.refreshPromotion();
assert.equal(profile.data.promotionQr, '');
assert.equal(profile.data.promotionProfile, null);

// 推广详情可预览、保存并分享同一张真实二维码，换账号后旧图不可操作。
login('303');
const promotion = pageFrom('packagePromotion/pages/promotion/promotion.js');
api.qrcode = () => Promise.resolve(qrFor('303'));
await promotion.onShow();
assert.ok(promotion.data.qr.includes('303'));
promotion.previewQr();
assert.equal(previews.at(-1).current, promotion.data.qr);
promotion.saveQr();
assert.equal(saved.at(-1).filePath, promotion.data.qr);
promotion.shareQr();
assert.equal(shared.at(-1).path, promotion.data.qr);
promotion.copyCode();
assert.equal(copied.at(-1), 'CODE303');
login('404');
const previewCount = previews.length;
promotion.previewQr();
assert.equal(previews.length, previewCount, '账号变化后不能打开旧推广图');
promotion.copyCode();
assert.equal(copied.length, 1, '账号变化后不能复制旧推广邀请码');

promotion.data.tab = 'fans';
api.fans = current =>
  Promise.resolve({
    records:
      current === 1
        ? [{ fanUserId: 11, nickName: '粉丝一', promoterLevel: 'VIP' }]
        : [{ fanUserId: 12, nickName: '粉丝二', promoterLevel: 'TOURIST' }],
    total: 2
  });
await promotion.onShow();
assert.equal(promotion.data.fans[0].levelName, 'VIP');
assert.equal(promotion.data.fanMore, true);
await promotion.moreFans();
assert.deepEqual(
  promotion.data.fans.map(fan => fan.fanUserId),
  [11, 12]
);
assert.equal(promotion.data.fanMore, false);

let resolveOldFans;
api.fans = () =>
  new Promise(resolve => {
    resolveOldFans = resolve;
  });
const oldFans = promotion.loadFans(true);
login('505');
api.fans = () => Promise.resolve({ records: [], total: 0 });
await promotion.onShow();
resolveOldFans({ records: [{ fanUserId: 13, nickName: '旧账号粉丝' }], total: 1 });
await oldFans;
assert.deepEqual(promotion.data.fans, [], '迟到的旧账号粉丝列表不能出现在新账号');
assert.equal(promotion.data.fanMore, false);

// 手动邀请码绑定收到旧账号的登录失效响应时，不得用新账号令牌重复绑定。
const requests = [];
const originalEnsureLogin = auth.ensureLogin;
wx.request = options => {
  requests.push(options);
};
auth.ensureLogin = () => Promise.resolve({ token: 'new-session-token' });
login('606');
const oldBinding = assert.rejects(api.bind('EARLY'));
login('707');
requests[0].success({ data: { code: 8888, message: '登录失效' } });
await new Promise(resolve => setTimeout(resolve, 0));
assert.equal(requests.length, 1, '旧账号的绑定失败不得自动重发到新账号');
await oldBinding;
auth.ensureLogin = originalEnsureLogin;

// 已经发出的旧账号手动绑定结果到达时，不能清空新账号输入或刷新旧归属。
let finishBinding;
api.bind = () =>
  new Promise(resolve => {
    finishBinding = resolve;
  });
login('808');
await promotion.onShow();
promotion.data.inviteInput = 'OLD';
const pendingBind = promotion.submitBind();
login('909');
await promotion.onShow();
promotion.data.inviteInput = 'NEW';
finishBinding({ parentUserId: 12 });
await pendingBind;
await new Promise(resolve => setTimeout(resolve, 0));
assert.equal(promotion.data.inviteInput, 'NEW', '旧账号绑定结果不能清空新账号输入');

console.log('个人中心推广码、粉丝入口与账号隔离回归测试通过');
