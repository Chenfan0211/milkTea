import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

const storage = {};
const navigation = [];
globalThis.wx = {
  getStorageSync: key => (storage[key] === undefined ? '' : storage[key]),
  setStorageSync: (key, value) => {
    storage[key] = value;
  },
  removeStorageSync: key => {
    delete storage[key];
  },
  showToast() {},
  showModal() {},
  navigateTo: options => navigation.push(options.url),
  showShareMenu() {},
  getWindowInfo: () => ({ statusBarHeight: 20 }),
  getMenuButtonBoundingClientRect: () => ({ height: 32, top: 26 }),
  request(options) {
    setTimeout(() => {
      options.success && options.success({ statusCode: 200, data: { code: 0, message: 'ok', data: {} } });
    }, 5);
  }
};

const appObj = {
  globalData: { points: 0, signedDates: [], pointsListeners: [] },
  subscribePoints() {
    return () => {};
  }
};
globalThis.getApp = () => appObj;

let pageDefinition = null;
globalThis.Page = definition => {
  pageDefinition = definition;
};

const api = require(path.join(root, 'utils/api.js'));
require(path.join(root, 'pages/profile/profile.js'));

function createPage() {
  const instance = Object.assign({}, pageDefinition);
  instance.data = JSON.parse(JSON.stringify(pageDefinition.data));
  instance.setData = function setData(updates) {
    this.data = Object.assign({}, this.data, updates);
  };
  return instance;
}

const legacyFunctions = [
  { id: 'share', label: '分享有礼', icon: '/assets/icons/lucide/share-2.svg' },
  { id: 'coupon-wallet', label: '我的券包', icon: '/assets/icons/lucide/ticket.svg' },
  { id: 'benefits', label: '会员权益', icon: '/assets/icons/lucide/member.svg' }
];

async function mount(config) {
  api.fetchProfileConfig = () => Promise.resolve(config);
  const page = createPage();
  page.onShow();
  await new Promise(resolve => setTimeout(resolve, 20));
  return page;
}

// 接口缺少 points-mall 时，前端也不得再强制补出时光值商城入口。
{
  const page = await mount({ functions: legacyFunctions, banners: [] });
  const mall = page.data.profileFunctions.filter(item => item.id === 'points-mall');
  assert.equal(mall.length, 0, '旧配置缺少 points-mall 时也不得补出时光值商城入口');
}

// 后端重新配置 points-mall 时，前端必须按配置恢复，不再自行强制注入。
{
  const page = await mount({
    functions: legacyFunctions.concat({
      id: 'points-mall',
      label: '时光值商城',
      icon: '/assets/icons/lucide/badge-japanese-yen.svg'
    }),
    banners: []
  });
  assert.equal(
    page.data.profileFunctions.filter(item => item.id === 'points-mall').length,
    1,
    '后端重新配置 points-mall 时前端必须按配置显示唯一入口'
  );
}

// 首帧（接口未返回前）也不得存在商城入口。
{
  const page = createPage();
  assert.equal(
    page.data.profileFunctions.filter(item => item.id === 'points-mall').length,
    0,
    '「我的」页初始数据不得包含时光值商城入口'
  );
}

// 无路由 id 的孤立配置项不得渲染，例如已废弃的“消息订阅”占位项。
{
  const page = await mount({
    functions: legacyFunctions.concat({
      icon: '/assets/icons/lucide/bell.svg',
      label: '消息订阅'
    }),
    banners: []
  });
  assert.equal(
    page.data.profileFunctions.some(item => !item.id && item.label === '消息订阅'),
    false,
    '无有效 id 的孤立消息订阅项必须隐藏'
  );
}

// 隐藏入口不影响历史页面和直接路由能力。
{
  const page = await mount({ functions: legacyFunctions, banners: [] });
  page.handleProfileAction({ currentTarget: { dataset: { id: 'points-mall', label: '时光值商城' } } });
  assert.equal(navigation.at(-1), '/pages/points-mall/points-mall', '时光值商城入口必须跳转 points-mall 首页');
}

console.log('「我的」页时光值商城入口隐藏与历史路由测试通过');
