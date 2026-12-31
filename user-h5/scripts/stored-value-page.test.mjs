import assert from 'node:assert/strict';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const pageRoot = path.join(root, 'pages/stored-value/stored-value');

for (const extension of ['js', 'json', 'wxml', 'wxss']) {
  assert.ok(fs.existsSync(`${pageRoot}.${extension}`), `缺少会员储值页文件: stored-value.${extension}`);
}

const appJson = JSON.parse(fs.readFileSync(path.join(root, 'app.json'), 'utf8'));
assert.ok(appJson.pages.includes('pages/stored-value/stored-value'), 'app.json 必须注册会员储值页');
assert.ok(
  !appJson.tabBar.list.some(item => item.pagePath === 'pages/stored-value/stored-value'),
  '会员储值页不得加入 TabBar'
);

const homeJs = fs.readFileSync(path.join(root, 'pages/home/home.js'), 'utf8');
assert.ok(
  homeJs.includes("id === 'stored-value'") && homeJs.includes('/pages/stored-value/stored-value'),
  '首页储值有礼入口必须跳转会员储值页'
);

const profileJs = fs.readFileSync(path.join(root, 'pages/profile/profile.js'), 'utf8');
const profileWxml = fs.readFileSync(path.join(root, 'pages/profile/profile.wxml'), 'utf8');
assert.ok(
  profileJs.includes("id === 'balance'") && profileJs.includes('/pages/stored-value/stored-value'),
  '我的页余额入口必须跳转会员储值页'
);
assert.ok(
  profileWxml.includes('aria-role="button"') && profileWxml.includes('aria-label="{{item.label}}"'),
  '我的页统计入口必须补充无障碍语义'
);

// 储值套餐数据已迁移到数据库（server/.../V6__seed_marketing.sql）。
// 这里从 seed 解析出与前端一致的结构，供断言使用。
const marketingSeed = fs.readFileSync(
  path.join(root, '..', 'server/src/main/resources/db/migration/V6__seed_marketing.sql'),
  'utf8'
);
const packageBlock = marketingSeed.match(
  /INSERT INTO stored_value_package \(id, code, name, amount, status\) VALUES([\s\S]*?);/
);
assert.ok(packageBlock, 'V6 seed 必须包含储值套餐初始化');
const packageRows = [...packageBlock[1].matchAll(/\((\d+), '([^']+)', '([^']+)', (\d+), '([^']+)'\)/g)];
const couponLinkBlock = marketingSeed.match(
  /INSERT INTO stored_value_package_coupon \(package_id, coupon_id, count\) VALUES([\s\S]*?);/
);
assert.ok(couponLinkBlock, 'V6 seed 必须包含储值套餐赠券配置');
const couponLinks = [...couponLinkBlock[1].matchAll(/\((\d+), (\d+), (\d+)\)/g)].map(m => ({
  packageId: Number(m[1]),
  couponId: Number(m[2]),
  count: Number(m[3])
}));
const couponBlock = marketingSeed.match(/INSERT INTO coupon \(id, code, name, type, amount, threshold[\s\S]*?;/);
assert.ok(couponBlock, 'V6 seed 必须包含优惠券模板');
const couponAmounts = {};
for (const m of couponBlock[0].matchAll(/\((\d+), '([^']+)', '([^']+)', '([^']+)', (\d+),/g)) {
  couponAmounts[Number(m[1])] = Math.round(Number(m[5]) / 100);
}
const storedValuePackages = packageRows.map(row => ({
  id: row[2],
  amount: Math.round(Number(row[4]) / 100),
  giftCouponAmounts: couponLinks
    .filter(link => link.packageId === Number(row[1]))
    .map(link => couponAmounts[link.couponId]),
  // buildStoredValueSummary 期望的赠券结构（数量按 V6 配置，2 张/份）
  coupons: couponLinks
    .filter(link => link.packageId === Number(row[1]))
    .map(link => ({
      id: 'stored-value-coupon-' + couponAmounts[link.couponId],
      amount: couponAmounts[link.couponId],
      quantity: Number(link.count) || 2,
      description: '储值赠送-' + couponAmounts[link.couponId] + '元代金券'
    })),
  // 使用说明改为「全局共用一份」，由后端随套餐 DTO 下发（app_config.stored_value_usage）
  usageParagraphs: ['1、本储值套餐包含：储值金额及对应赠送优惠券（满9.9可使用）。', '最终解释权归五零时光所有。']
}));
assert.deepEqual(
  storedValuePackages
    .filter(item => item.id === 'stored-value-100')
    .map(item => ({
      id: item.id,
      amount: item.amount,
      couponAmounts: item.giftCouponAmounts
    })),
  [{ id: 'stored-value-100', amount: 100, couponAmounts: [5, 2] }],
  '100 元储值套餐必须包含 5 元与 2 元赠券（V6 seed 口径）'
);

const { buildStoredValueSummary, changeStoredValueQuantity, MAX_STORED_VALUE_QUANTITY } = require(
  path.join(root, 'utils/stored-value.js')
);
assert.equal(MAX_STORED_VALUE_QUANTITY, 10, '储值份数上限必须为 10');
assert.equal(changeStoredValueQuantity(1, -1), 1, '数量不得低于 1');
assert.equal(changeStoredValueQuantity(10, 1), 10, '数量不得超过 10');
const summary = buildStoredValueSummary(storedValuePackages[0], 2);
assert.equal(summary.totalAmount, 200, '两份储值套餐总价必须为 200 元');
assert.deepEqual(
  summary.giftItems.map(item => item.quantity),
  [4, 4],
  '赠送券数量必须按套餐份数倍增（V6 seed 每份 2 张）'
);
// 使用说明改为全局共用一份（后台 app_config 配置），不再按金额/券数动态拼接
assert.deepEqual(
  summary.usageParagraphs,
  storedValuePackages[0].usageParagraphs,
  '使用说明必须直接采用套餐 DTO 下发的全局说明'
);
assert.ok(
  summary.usageParagraphs.length > 0 && summary.usageParagraphs[0].includes('储值套餐包含'),
  '使用说明必须来自后端全局配置，而非前端硬编码'
);

let pageDefinition;
globalThis.Page = definition => {
  pageDefinition = definition;
};
require(`${pageRoot}.js`);
function createBoundaryContext(quantity) {
  return {
    data: { quantity, selectedPackage: storedValuePackages[0] },
    updateCount: 0,
    updateSummary() {
      this.updateCount += 1;
    }
  };
}
const minusBoundary = createBoundaryContext(1);
pageDefinition.changeQuantity.call(minusBoundary, { currentTarget: { dataset: { delta: -1 } } });
assert.equal(minusBoundary.updateCount, 0, '数量为 1 时不得重复更新摘要');
const plusBoundary = createBoundaryContext(MAX_STORED_VALUE_QUANTITY);
pageDefinition.changeQuantity.call(plusBoundary, { currentTarget: { dataset: { delta: 1 } } });
assert.equal(plusBoundary.updateCount, 0, '数量达到上限时不得重复更新摘要');

// ---------- 多张储值卡选择（第 15 期）----------
// 需求：后台可配置多张储值卡，小程序需全部展示供用户选择。
// 这里覆盖「归一化 → 默认选中 → 选中态驱动摘要」三段链路，
// 并断言 WXML 用 wx:for 渲染全部套餐（而非只渲染单张）。
const { normalizePackage, pickDefaultPackageIndex } = require(path.join(root, 'utils/stored-value.js'));

// 金额换算：后端「分」-> 页面「元」
const normalized = normalizePackage({
  id: 7,
  code: 'stored-value-300',
  name: '充300送优惠券',
  amount: 30000,
  coupons: [{ couponId: 2, amount: 500, quantity: 3, description: '储值赠送-5元代金券' }],
  usageParagraphs: ['说明一', '说明二']
});
assert.equal(normalized.amount, 300, '套餐金额必须由分换算为元');
assert.equal(normalized.coupons[0].amount, 5, '赠券面额必须由分换算为元');
assert.equal(normalized.coupons[0].quantity, 3, '赠券张数必须透传后台配置');
assert.ok(normalized.benefitText.includes('5元代金券×3'), '卡面副标题必须展示赠券摘要');
assert.deepEqual(normalized.usageParagraphs, ['说明一', '说明二'], '使用说明必须透传后台配置');

// 后台未配赠券时不得展示空白副标题
assert.equal(normalizePackage({ id: 8, amount: 10000, coupons: [] }).benefitText, '无赠券', '无赠券时必须展示明确文案');

// 默认选中：取中位档，避免一进页面就选最低档
assert.equal(pickDefaultPackageIndex([]), -1, '无套餐时返回 -1，页面据此展示空态');
assert.equal(pickDefaultPackageIndex([{}]), 0, '单张卡时选中第 0 张');
assert.equal(pickDefaultPackageIndex([{}, {}, {}]), 1, '三张卡时默认选中中间档');

// 选中切换必须驱动摘要重算（赠券与金额随选中卡变化）
const selectionCtx = {
  data: { packages: [], selectedPackage: {}, selectedIndex: -1, quantity: 2 },
  summaryCalls: [],
  setData(updates) {
    Object.assign(this.data, updates);
  },
  updateSummary(quantity) {
    this.summaryCalls.push(quantity);
  }
};
const threePackages = [
  normalizePackage({ id: 1, amount: 10000, coupons: [] }),
  normalizePackage({ id: 2, amount: 20000, coupons: [] }),
  normalizePackage({ id: 3, amount: 50000, coupons: [] })
];
pageDefinition.applySelection.call(selectionCtx, threePackages, 1, 2);
assert.equal(selectionCtx.data.selectedIndex, 1, '选中的下标必须写入 data');
assert.equal(selectionCtx.data.selectedPackage.amount, 200, '选中套餐必须同步到 selectedPackage');
assert.deepEqual(selectionCtx.summaryCalls, [2], '切换套餐必须重算摘要且保留当前份数');

// 点击同一张卡不重复重算（避免无谓渲染）
pageDefinition.selectPackage.call(selectionCtx, { currentTarget: { dataset: { index: 1 } } });
assert.deepEqual(selectionCtx.summaryCalls, [2], '点击已选中卡片不得重复触发摘要更新');

// 非法下标必须被忽略，避免越界读到 undefined
pageDefinition.selectPackage.call(selectionCtx, { currentTarget: { dataset: { index: 99 } } });
assert.equal(selectionCtx.data.selectedIndex, 1, '越界下标不得改变选中态');

const pageWxml = fs.readFileSync(`${pageRoot}.wxml`, 'utf8');
const pageWxss = fs.readFileSync(`${pageRoot}.wxss`, 'utf8');
const pageJs = fs.readFileSync(`${pageRoot}.js`, 'utf8');
assert.ok(
  pageWxml.includes('<navigation-bar') && pageWxml.includes('title="会员储值"') && pageWxml.includes('back="{{true}}"'),
  '储值页必须使用带返回按钮的自定义导航栏'
);
assert.ok(
  !pageWxml.includes('search="{{true}}"') && !pageWxml.includes('bind:search='),
  '储值页导航栏不得保留无功能搜索入口'
);
assert.ok(
  pageWxml.includes('stored-value-scroll') && pageWxml.includes('stored-value-bar'),
  '储值页必须包含滚动区和固定底部操作栏'
);
assert.ok(
  pageWxml.includes('stored-value-banner.jpg') &&
    pageWxml.includes('gift-brand.svg') &&
    pageWxml.includes('file-search-brand.svg'),
  '储值页必须使用约定的运行图和 Lucide 图标'
);
assert.ok(
  pageWxml.includes('/assets/icons/lucide/refresh-cw.svg') && !pageWxml.includes('locate-fixed.svg'),
  '门店切换必须使用循环箭头图标'
);
assert.ok(
  pageWxml.includes("quantity === maxQuantity ? 'is-disabled'") &&
    pageWxml.includes('aria-disabled="{{quantity === maxQuantity}}"'),
  '步进器达到上限时必须展示禁用态'
);
assert.ok(pageWxml.includes('content-section content-section--gift'), '赠送优惠区块必须使用独立间距类');
assert.ok(!pageWxml.includes('content-section--usage'), '使用说明不得保留冗余的内容区块修饰类');
assert.ok(pageWxml.includes('hover-class="stored-value-bar__button--pressed"'), '主按钮必须提供按压反馈');
assert.ok(pageWxml.includes('balance-card__value ellipsis'), '长余额必须复用全局省略规则');
assert.ok(
  /\.content-section--gift\s*\{[\s\S]*?padding-top:\s*20rpx/.test(pageWxss),
  '充值卡到赠送优惠标题必须增加 20rpx 间距'
);
assert.ok(
  /\.gift-list\s*\{[^}]*margin-top:\s*24rpx/.test(pageWxss) && !/\.gift-list\s*\{[^}]*padding-bottom:/.test(pageWxss),
  '赠券列表首项间距必须规范且不得保留无效底部间距'
);
assert.ok(
  /\.gift-item\s*\{[^}]*margin-top:\s*20rpx[^}]*flex:\s*1[^}]*min-width:\s*0/.test(pageWxss),
  '赠券列表必须使用规范行距并支持长文案收缩'
);
assert.ok(
  /\.store-row__name\s*\{[^}]*flex:\s*1[^}]*min-width:\s*0/.test(pageWxss) &&
    !/\.store-row__name\s*\{[^}]*max-width:/.test(pageWxss),
  '门店名必须可收缩且不得固定最大宽度'
);
assert.ok(
  /\.balance-card__value\s*\{[^}]*display:\s*block[^}]*max-width:\s*100%/.test(pageWxss),
  '余额内容必须限制在余额卡文字区内'
);
assert.ok(
  /\.quantity-stepper__button\.is-disabled\s*\{[^}]*pointer-events:\s*none/.test(pageWxss),
  '禁用步进器必须阻止连续点击'
);
assert.ok(
  /\.stored-value-bar__button--pressed\s*\{[^}]*background:\s*var\(--brand-dark\)/.test(pageWxss),
  '主按钮按压态必须使用品牌深色 token'
);
assert.ok(
  /\.usage-list__paragraph \+ \.usage-list__paragraph\s*\{[^}]*margin-top:\s*8rpx/.test(pageWxss),
  '使用说明段落之间必须保留 8rpx 间距'
);
assert.ok(/\.usage-list__paragraph\s*\{[^}]*word-break:\s*break-word/.test(pageWxss), '使用说明必须支持长文本换行');
assert.ok(
  pageJs.includes('handleRecord') && pageJs.includes('/pages/stored-value-records/stored-value-records'),
  '储值页「记录」必须跳转储值记录页'
);
assert.ok(!pageWxml.includes('settings-brand.svg') && !pageJs.includes('handleManage'), '储值页必须去掉「管理」入口');
assert.ok(!pageJs.includes('handleSearch'), '储值页不得保留无功能搜索处理函数');
assert.ok(pageJs.includes('changeQuantity') && pageJs.includes('handleRecharge'), '储值页必须实现数量切换与储值交互');
assert.ok(
  pageWxss.includes('var(--page-gutter)') &&
    pageWxss.includes('var(--brand-green)') &&
    pageWxss.includes('var(--radius-lg)'),
  '储值页样式必须引用设计 token'
);
const storedValueColorLiterals = [
  ...new Set(
    [...pageWxss.matchAll(/#[0-9A-Fa-f]{3,8}\b/g)]
      .map(match => match[0])
      .filter(color => color.toUpperCase() !== '#FFFFFF')
  )
];
assert.deepEqual(storedValueColorLiterals, [], '储值页 WXSS 不得写死设计系统外的颜色');
assert.ok(!/rgba?\(/.test(pageWxss), '储值页 WXSS 不得写死 rgba 颜色');
assert.ok(!/\b\d+px\b/.test(pageWxss), '储值页 WXSS 不得使用 px');
const spacingDeclarations = [...pageWxss.matchAll(/(?:margin|padding)(?:-[a-z]+)?\s*:\s*([^;]+)/g)];
const spacingValues = spacingDeclarations.flatMap(match =>
  [...match[1].matchAll(/(-?\d+)rpx/g)].map(value => Number(value[1]))
);
const invalidSpacingValues = [
  ...new Set(spacingValues.filter(value => ![4, 8, 12, 16, 20, 24, 32, 40].includes(value)))
];
assert.deepEqual(invalidSpacingValues, [], '储值页 margin/padding 只能使用设计系统八档间距');
const fontSizeLiterals = [...pageWxss.matchAll(/font-size:\s*(\d+rpx)/g)].map(match => match[1]);
assert.deepEqual(fontSizeLiterals, [], '储值页字号必须引用设计 token');

const iconScript = fs.readFileSync(path.join(root, 'scripts/sync-lucide-icons.mjs'), 'utf8');
for (const icon of ['gift-brand', 'receipt-brand', 'file-search-brand', 'plus-brand', 'refresh-cw', 'check-brand']) {
  assert.ok(iconScript.includes(`output: '${icon}'`), `Lucide 映射必须包含 ${icon}`);
  assert.ok(fs.existsSync(path.join(root, `assets/icons/lucide/${icon}.svg`)), `缺少 Lucide 运行图标: ${icon}.svg`);
}

const imagePath = path.join(root, 'assets/images/3x/stored-value-banner.jpg');
assert.ok(fs.existsSync(imagePath), '缺少 3x 储值卡横幅图');

// ---------- 建单参数位置与模拟入账开关 ----------
{
  const apiJs = fs.readFileSync(path.join(root, 'utils/api.js'), 'utf8');
  const controllerJava = fs.readFileSync(
    path.join(root, '../trade-service/src/main/java/com/wuling/trade/pay/storedvalue/StoredValuePayController.java'),
    'utf8'
  );
  const applicationYml = fs.readFileSync(
    path.join(root, '../trade-service/src/main/resources/application.yml'),
    'utf8'
  );

  assert.ok(
    apiJs.includes('packageId=${encodeURIComponent(packageId)}'),
    '储值建单必须把 packageId 放在 query 参数，后端的 @RequestParam 才能收到'
  );
  assert.ok(
    apiJs.includes('storeSubjectId=${encodeURIComponent(storeSubjectId)}'),
    '储值建单必须可携带系统门店 subjectId'
  );
  assert.ok(
    !/url:\s*'\/api\/v1\/app\/stored-value\/orders',[\s\S]{0,80}data:\s*\{\s*packageId/.test(apiJs),
    '储值建单不得继续把 packageId 放在 JSON body'
  );
  assert.ok(
    applicationYml.includes('stored-value-demo-enabled: ${STORED_VALUE_DEMO_ENABLED:true}'),
    '储值模拟入账必须支持 STORED_VALUE_DEMO_ENABLED 且默认开启'
  );
  assert.ok(
    /boolean\s+mockCollection\s*=\s*"MOCK"\.equalsIgnoreCase\(paymentService\.storedValueCollectChannel\(orderNo\)\)/.test(
      controllerJava
    ) && /if\s*\(storedValueDemoEnabled\s*&&\s*mockCollection\)/.test(controllerJava),
    '模拟入账必须同时受配置开关与原订单实际收款通道约束'
  );
  assert.ok(
    controllerJava.includes('markPaid(orderNo, "DEMO-" + orderNo, null, order.getAmount())'),
    '模拟充值必须复用现有 markPaid 幂等入账端口'
  );
}
console.log('会员储值页路由、数据和交互测试通过');
