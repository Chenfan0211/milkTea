import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { createRequire } from 'node:module';
import { beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const api = require('../utils/api');
const auth = require('../utils/auth');
const entryLogin = require('../utils/entry-login');
const promotionShare = require('../utils/promotion-share');
const withdrawAttempt = require('../utils/withdraw-attempt');
const referrer = require('../utils/referrer');
const storage = new Map();
const bindings = [];
let attribution;
let attributionFailure;
let bindReply;
let orderPayload;
let paymentPaid;
let paymentRequests;
let registrationReferrerId;
const tick = () => new Promise(resolve => setImmediate(resolve));

test('提现未知结果在页面重进后复用原编号，确认后方可创建新编号', () => {
  assert.equal(withdrawAttempt.parseWithdrawalFen('12.34'), 1234);
  assert.equal(withdrawAttempt.parseWithdrawalFen('12.345'), 0);
  const first = withdrawAttempt.retainWithdrawalAttempt('withdraw-user', '301', 'WXPAY', 1234);
  const reloaded = withdrawAttempt.retainWithdrawalAttempt('withdraw-user', '301', 'WXPAY', 1234);
  assert.equal(first.id, reloaded.id);
  assert.notEqual(first.id, withdrawAttempt.retainWithdrawalAttempt('other-user', '301', 'WXPAY', 1234).id);
  withdrawAttempt.completeWithdrawalAttempt(first);
  assert.notEqual(first.id, withdrawAttempt.retainWithdrawalAttempt('withdraw-user', '301', 'WXPAY', 1234).id);
});

global.wx = {
  getStorageSync: key => storage.get(key) || '',
  setStorageSync: (key, value) => storage.set(key, value),
  removeStorageSync: key => storage.delete(key),
  showShareMenu() {},
  showLoading() {},
  hideLoading() {},
  requestPayment(options) {
    paymentRequests.push('requestPayment');
    options.success();
  },
  request({ url, data, header, success, fail }) {
    if (url.endsWith('/app/promotion/profile')) {
      assert.equal(header.Authorization, 'Bearer test-session');
      if (attributionFailure) return fail({ errMsg: 'attribution unavailable' });
      return success({ data: { code: 0, data: attribution } });
    }
    if (url.endsWith('/app/promotion/bind')) {
      assert.equal(header.Authorization, 'Bearer test-session');
      bindings.push(data);
      const reply = typeof bindReply === 'function' ? bindReply(data.inviteCode) : bindReply;
      return reply ? success({ data: reply }) : fail({ errMsg: 'network unavailable' });
    }
    if (url.endsWith('/app/promotion/upgrade')) {
      paymentRequests.push('create');
      assert.deepEqual(data, { level: 'VIP', payChannel: 'WXPAY', clientRequestId: 'level-request' });
      return success({
        data: { code: 0, data: { orderNo: 'PR123', payStatus: 'UNPAID', amount: 19800, payChannel: 'WXPAY' } }
      });
    }
    if (url.endsWith('/app/payments/promotion/prepay')) {
      paymentRequests.push('prepay');
      assert.equal(data.orderNo, 'PR123');
      return success({
        data: {
          code: 0,
          data: {
            params: {
              timeStamp: '1',
              nonceStr: 'nonce',
              package: 'prepay_id=x',
              signType: 'RSA',
              paySign: 'test-signature'
            }
          }
        }
      });
    }
    if (url.endsWith('/app/promotion/orders/PR123')) {
      paymentRequests.push('check');
      return success({ data: { code: 0, data: { orderNo: 'PR123', payStatus: paymentPaid ? 'PAID' : 'UNPAID' } } });
    }
    if (url.endsWith('/app/promotion/orders')) {
      assert.deepEqual(data, { current: 1, size: 20 });
      return success({
        data: { code: 0, data: { records: [{ orderNo: 'PR123', payStatus: 'PAID', refundable: true }], total: 1 } }
      });
    }
    if (url.endsWith('/app/payments/promotion/cancel')) {
      assert.deepEqual(data, { orderNo: 'PR123' });
      return success({ data: { code: 0, data: { orderNo: 'PR123', payStatus: 'CANCELLED' } } });
    }
    if (url.endsWith('/app/payments/promotion/refund')) {
      assert.deepEqual(data, { orderNo: 'PR123', reason: '用户申请退款' });
      return success({
        data: { code: 0, data: { refundNo: 'RF123', orderNo: 'PR123', amount: 19800, status: 'REFUNDING' } }
      });
    }
    if (url.endsWith('/app/promotion/finance/summary')) {
      return success({
        data: {
          code: 0,
          data: { subjectId: 301, availableBalance: 1000, withdrawableBalance: 300, pendingChannelAmount: 700 }
        }
      });
    }
    if (url.endsWith('/app/promotion/finance/dividends')) {
      return success({
        data: {
          code: 0,
          data: {
            records: [
              {
                amount: 700,
                wxAmount: 0,
                yeepayAmount: 700,
                pendingChannelAmount: 700,
                fundingStatus: 'PENDING_CHANNEL'
              }
            ],
            total: 1
          }
        }
      });
    }
    if (url.endsWith('/app/promotion/finance/withdrawals')) {
      assert.deepEqual(data, { current: 1, size: 20 });
      return success({
        data: { code: 0, data: { records: [{ withdrawNo: 'WD123', amount: 1234, status: 'APPLIED' }], total: 1 } }
      });
    }
    if (url.endsWith('/app/promotion/finance/withdraw')) {
      assert.deepEqual(data, { amount: 1234, clientRequestId: 'withdraw-request' });
      return success({ data: { code: 0, data: { status: 'PENDING' } } });
    }
    if (url.endsWith('/app/auth/register-by-sms')) {
      assert.equal(data.referrerId, registrationReferrerId);
      return success({ data: { code: 0, data: { userId: 50, token: 'test-session' } } });
    }
    throw new Error('Unexpected request ' + url);
  }
};

api.fetchMallCategories = async () => [];
api.fetchMallProducts = async () => ({ records: [] });
api.fetchMallProductDetail = async id => ({ id, skus: [] });
api.fetchMyRoles = async () => ({ roles: [] });
api.createMallOrder = async payload => {
  orderPayload = payload;
  throw new Error('stop before payment');
};

function loadPage(route) {
  const filename = fileURLToPath(new URL('../' + route + '.js', import.meta.url));
  let definition;
  vm.runInNewContext(
    fs.readFileSync(filename, 'utf8'),
    {
      Page: value => {
        definition = value;
      },
      require: createRequire(filename),
      wx: global.wx
    },
    { filename }
  );
  return {
    ...definition,
    route,
    data: structuredClone(definition.data),
    setData(patch) {
      Object.assign(this.data, patch);
    }
  };
}

function page(name) {
  return loadPage('packageMall/pages/' + name + '/' + name);
}

function signIn(userId = 50) {
  auth.saveSession({ userId, token: 'test-session' });
}

beforeEach(async () => {
  await tick();
  storage.clear();
  bindings.length = 0;
  attribution = { inviteCode: 'OWN50', promoterLevel: 'TOURIST', parentUserId: null };
  attributionFailure = false;
  bindReply = { code: 0, data: { inviteCode: 'OWN50', parentUserId: 73 } };
  orderPayload = undefined;
  paymentPaid = false;
  paymentRequests = [];
  registrationReferrerId = 51;
});

test('商城分享使用本人邀请码，不把自身上级转发为新用户归属', async () => {
  signIn();
  attribution.parentUserId = 73;
  const product = page('product-detail');
  product.onLoad({ id: 9 });
  await tick();
  const share = await product.onShareAppMessage().promise;
  assert.equal(share.path, '/packageMall/pages/product-detail/product-detail?id=9&referrerId=50&inviteCode=OWN50');
  assert.equal((await product.onShareTimeline().promise).query, 'id=9&referrerId=50&inviteCode=OWN50');
});

test('游客通过分享进入后注册，保留邀请代码并提交直属绑定', async () => {
  const home = page('home');
  home.onLoad({ referrerId: '51', inviteCode: 'FIRST' });
  await tick();
  assert.equal(referrer.getReferrerId(), 51);
  assert.deepEqual(bindings, []);
  await auth.registerBySms('test-register', '13000000000', '123456');
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }]);
  assert.equal(referrer.getReferrerId(), null);
});

test('游客先扫码再收到推广分享，注册不能被后来分享的推荐人覆盖', async () => {
  registrationReferrerId = null;
  // 之前普通分享的推荐人也不能覆盖本次首个推广码。
  promotionShare.captureEntry({ query: { referrerId: '99' } });
  promotionShare.captureEntry({ path: 'pages/launch/launch', query: { scene: 'FIRST' } });
  const launch = loadPage('pages/launch/launch');
  launch.bootstrap = () => {};
  launch.onLoad({ inviteCode: 'SECOND', referrerId: '52' });
  await auth.registerBySms('test-register', '13000000000', '123456');
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }]);
});

test('游客先收到商城分享再收到其他邀请，注册仍保留第一推广分享的奖励关系', async () => {
  promotionShare.captureEntry({ query: { inviteCode: 'FIRST', referrerId: '51' } });
  promotionShare.captureEntry({ query: { inviteCode: 'SECOND', referrerId: '52' } });
  promotionShare.captureEntry({ query: { referrerId: '53' } });
  await auth.registerBySms('test-register', '13000000000', '123456');
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }]);
});

test('仅分享有礼推荐人参数时保留原注册奖励流程', async () => {
  promotionShare.captureEntry({ query: { referrerId: '51' } });
  await auth.registerBySms('test-register', '13000000000', '123456');
  await tick();
  assert.deepEqual(bindings, []);
});

test('已登录用户打开推广和普通分享，不为设备后续账号留下注册推荐人', async () => {
  signIn();
  promotionShare.captureEntry({ query: { inviteCode: 'FIRST', referrerId: '51' } });
  promotionShare.captureEntry({ query: { referrerId: '52' } });
  await tick();
  auth.clearSession();
  registrationReferrerId = null;
  await auth.registerBySms('test-register', '13000000000', '123456');
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }]);
});

test('游客收到分享后静默登录已有账号，注册推荐暂存不会留给下一账号', async () => {
  promotionShare.captureEntry({ query: { referrerId: '51' } });
  assert.equal(referrer.getReferrerId(), 51);
  signIn();
  await tick();
  assert.equal(referrer.getReferrerId(), null);
  auth.clearSession();
  registrationReferrerId = null;
  await auth.registerBySms('test-register', '13000000000', '123456');
});

test('手动绑定遇到账号切换时，原账号响应不能回填给新账号', async () => {
  signIn();
  bindReply = () => {
    signIn(51);
    return { code: 0, data: { inviteCode: 'OWN50', parentUserId: 73 } };
  };
  await assert.rejects(promotionShare.bindInviteCode('FIRST'), /登录账号已变化/);
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }]);
});

test('扫码冷启动解析邀请码，恢复商城路由同时丢弃未知参数', async () => {
  const path = 'packageMall/pages/product-detail/product-detail';
  promotionShare.captureEntry({ path, query: { id: '9', scene: 'inviteCode%3DFIRST' } });
  assert.deepEqual(bindings, []);
  signIn();
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }]);
  assert.equal(
    entryLogin.resolveEntryTarget({ from: path, query: 'id=9&inviteCode=FIRST&ignore=1' }),
    '/' + path + '?id=9&inviteCode=FIRST'
  );
});

test('专属推广码扫码启动进入线上商城首页，未知入口和普通深链沿用原路由', () => {
  assert.equal(entryLogin.resolveEntryTarget({ scene: 'FIRST' }), '/packageMall/pages/home/home');
  assert.equal(entryLogin.resolveEntryTarget({ scene: 'inviteCode%3DFIRST' }), '/packageMall/pages/home/home');
  assert.equal(entryLogin.resolveEntryTarget({ inviteCode: 'FIRST' }), '/packageMall/pages/home/home');
  assert.equal(entryLogin.resolveEntryTarget({ scene: '%E0%A4' }), '/pages/home/home');
  assert.equal(
    entryLogin.resolveEntryTarget({ from: 'pages/coupon-stores/coupon-stores', query: 'couponId=9', scene: 'FIRST' }),
    '/pages/coupon-stores/coupon-stores?couponId=9'
  );
  assert.equal(
    entryLogin.resolveEntryTarget({ from: 'packageRole/role-withdraw/role-withdraw', scene: 'FIRST' }),
    '/pages/home/home'
  );
});

test('热启动扫推广码时确认归属，后台唤醒正常入口可重试当前账号未确认的邀请', async () => {
  signIn();
  bindReply = null;
  promotionShare.captureEntry({ path: 'pages/launch/launch', query: { scene: 'FIRST' } });
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }]);
  bindReply = { code: 0, data: { inviteCode: 'OWN50', parentUserId: 73 } };
  promotionShare.captureEntry({ path: 'pages/home/home', query: {} });
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }, { inviteCode: 'FIRST' }]);
  assert.equal(promotionShare.cachedProfile().parentUserId, 73);
});

test('未登录先扫无效码再扫有效码，登录后按首次有效邀请码绑定', async () => {
  bindReply = inviteCode =>
    inviteCode === 'INVALID'
      ? { code: 400, message: '邀请码无效' }
      : { code: 0, data: { inviteCode: 'OWN50', parentUserId: 76 } };
  promotionShare.captureEntry({ path: 'pages/launch/launch', query: { scene: 'INVALID' } });
  promotionShare.captureEntry({ path: 'pages/launch/launch', query: { scene: 'VALID' } });
  signIn();
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'INVALID' }, { inviteCode: 'VALID' }]);
  assert.equal(promotionShare.cachedProfile().parentUserId, 76);
});

test('游客重复扫描不同邀请码仍优先处理第一次待确认关系', async () => {
  promotionShare.capture({ inviteCode: 'FIRST' });
  promotionShare.capture({ inviteCode: 'SECOND' });
  signIn();
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }]);
});

test('链接绑定失败保留待处理关系，只应用于原账号', async () => {
  signIn();
  bindReply = null;
  promotionShare.capture({ inviteCode: 'FIRST' });
  await tick();
  signIn(51);
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }]);
  bindReply = { code: 0, data: { inviteCode: 'OWN50', parentUserId: 73 } };
  signIn();
  await tick();
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }, { inviteCode: 'FIRST' }]);
});

test('邀请绑定网络异常阻止建单，重试成功后可下单且不透传邀请码', async () => {
  signIn();
  bindReply = null;
  promotionShare.capture({ inviteCode: 'FIRST' });
  await tick();
  const checkout = page('checkout');
  checkout.data.selectedAddress = { id: 2 };
  checkout.validateCurrentItems = async () => [{ skuId: 8, quantity: 1 }];
  await assert.rejects(checkout.createAndPay(), /邀请归属/);
  assert.equal(orderPayload, undefined);
  bindReply = { code: 0, data: { inviteCode: 'OWN50', parentUserId: 73 } };
  await assert.rejects(checkout.createAndPay(), /stop before payment/);
  assert.equal(orderPayload.addressId, 2);
  assert.equal('inviteCode' in orderPayload, false);
});

test('服务端判定邀请无效时清除待处理状态并允许下单', async () => {
  signIn();
  bindReply = { code: 400, message: '邀请码无效' };
  promotionShare.capture({ inviteCode: 'FIRST' });
  await tick();
  const checkout = page('checkout');
  checkout.data.selectedAddress = { id: 2 };
  checkout.validateCurrentItems = async () => [{ skuId: 8, quantity: 1 }];
  await assert.rejects(checkout.createAndPay(), /stop before payment/);
  assert.equal(orderPayload.addressId, 2);
  assert.deepEqual(bindings, [{ inviteCode: 'FIRST' }]);
});

test('报价期间收到新邀请，建单前仍确认绑定', async () => {
  signIn();
  bindReply = null;
  const checkout = page('checkout');
  checkout.data.selectedAddress = { id: 2 };
  checkout.validateCurrentItems = async () => {
    promotionShare.capture({ inviteCode: 'FIRST' });
    return [{ skuId: 8, quantity: 1 }];
  };
  await assert.rejects(checkout.createAndPay(), /邀请归属/);
  assert.equal(orderPayload, undefined);
  bindReply = { code: 400 };
  signIn();
  await tick();
});

test('金额以分解析且不接受超出两位的小数', () => {
  const promotionApi = require('../utils/promotion-api');
  assert.equal(promotionApi.parseAmount('0.10'), 10);
  assert.equal(promotionApi.parseAmount('100.01'), 10001);
  assert.equal(promotionApi.parseAmount('1.009'), 0);
  assert.equal(promotionApi.parseAmount('-2'), 0);
});

test('推广开通支付成功必须查单确认服务端已付', async () => {
  signIn();
  const promotionApi = require('../utils/promotion-api');
  const order = await promotionApi.upgrade('VIP', 'level-request');
  assert.equal(promotionApi.isPaid(order), false);
  paymentPaid = true;
  const result = await promotionApi.launchPayment(order);
  assert.equal(promotionApi.isPaid(result), true);
  assert.deepEqual(paymentRequests, ['create', 'prepay', 'requestPayment', 'check']);
});

test('取消微信支付以后端未付状态为准，不虚构等级生效', async () => {
  signIn();
  const promotionApi = require('../utils/promotion-api');
  const original = wx.requestPayment;
  wx.requestPayment = options => {
    paymentRequests.push('requestPayment');
    options.fail({ errMsg: 'requestPayment:fail cancel' });
  };
  try {
    const result = await promotionApi.launchPayment({ orderNo: 'PR123', payChannel: 'WXPAY' });
    assert.equal(promotionApi.isPaid(result), false);
    assert.deepEqual(paymentRequests, ['prepay', 'requestPayment', 'check']);
  } finally {
    wx.requestPayment = original;
  }
});

test('个人提现按分调用真实接口并保留服务端审核状态', async () => {
  signIn();
  const promotionApi = require('../utils/promotion-api');
  const result = await promotionApi.withdraw({
    amount: promotionApi.parseAmount('12.34'),
    clientRequestId: 'withdraw-request'
  });
  assert.equal(result.status, 'PENDING');
});

test('推广开通记录分页及整单退款请求保留真实退款处理中状态', async () => {
  signIn();
  const promotionApi = require('../utils/promotion-api');
  const result = await promotionApi.orders();
  assert.equal(result.records[0].refundable, true);
  const refund = await promotionApi.refund(result.records[0].orderNo, '用户申请退款');
  assert.equal(refund.status, 'REFUNDING');
  assert.equal(promotionApi.statusName(refund.status), '退款处理中');
});

test('个人提现记录真实查询审核状态和金额', async () => {
  signIn();
  const promotionApi = require('../utils/promotion-api');
  const result = await promotionApi.withdrawals();
  assert.equal(promotionApi.fenText(result.records[0].amount), '12.34');
  assert.equal(promotionApi.statusName(result.records[0].status), '待审核');
});

test('待支付开通单调用真实关单接口，以服务端取消状态为准', async () => {
  signIn();
  const promotionApi = require('../utils/promotion-api');
  const canceled = await promotionApi.cancel('PR123');
  assert.equal(canceled.payStatus, 'CANCELLED');
  assert.equal(promotionApi.isClosed(canceled), true);
});

test('个人收益入驻及结算卡只接受当前用户自己的已确认推广主体', async () => {
  signIn();
  const promotionApi = require('../utils/promotion-api');
  assert.deepEqual(await promotionApi.paymentSubject('301'), { id: 301, label: '个人收益' });
  await assert.rejects(promotionApi.paymentSubject('302'), /无权操作/);
});

test('本地账面余额与渠道可提现额、待渠道清算分红分别展示', async () => {
  signIn();
  const promotionApi = require('../utils/promotion-api');
  const summary = await promotionApi.summary();
  assert.equal(promotionApi.fenText(summary.availableBalance), '10.00');
  assert.equal(promotionApi.fenText(summary.withdrawableBalance), '3.00');
  assert.equal(promotionApi.fenText(summary.pendingChannelAmount), '7.00');
  const result = await promotionApi.dividends();
  assert.equal(promotionApi.fundingName(result.records[0].fundingStatus), '待渠道清算');
  assert.equal(promotionApi.fundingName('AVAILABLE'), '已确认资金渠道');
  assert.equal(promotionApi.fundingName('RETURN_PENDING'), '待渠道退回');
  assert.equal(promotionApi.statusName('ADJUSTMENT_PENDING'), '待退款冲正');
});
