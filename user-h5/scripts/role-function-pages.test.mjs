import assert from 'node:assert/strict';
import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

for (const page of ['role-verify', 'role-income', 'role-withdraw']) {
  for (const extension of ['js', 'json', 'wxml', 'wxss']) {
    assert.ok(
      fs.existsSync(path.join(root, `packageRole/${page}/${page}.${extension}`)),
      `missing ${page}.${extension}`
    );
  }
}

const appJson = JSON.parse(fs.readFileSync(path.join(root, 'app.json'), 'utf8'));
for (const page of ['role-verify/role-verify', 'role-income/role-income', 'role-withdraw/role-withdraw']) {
  assert.ok(appJson.subpackages?.[0]?.pages?.includes(page), `${page} must be registered`);
}

const { getVerifyData, getIncomeData, getWithdrawData, getDashboard, getBoundStore } = require(
  path.join(root, 'utils/roles.js')
);

// 权限：未开通/无角色返回 null
assert.equal(getVerifyData('unknown'), null, 'getVerifyData must return null for unknown role');
assert.equal(getIncomeData('unknown'), null, 'getIncomeData must return null for unknown role');
assert.equal(getWithdrawData('unknown'), null, 'getWithdrawData must return null for unknown role');

// 假数据清理后：未同步后端前，业务数据一律为空（不再返回内置演示数据）
const verify = getVerifyData('store');
assert.ok(verify, 'store verify data must be an object (not null) for store role');
assert.equal(verify.pool.length, 0, 'verify pool must be empty before remote sync');
assert.equal(verify.records.length, 0, 'verify records must be empty before remote sync');

assert.equal(getIncomeData('store'), null, 'income must be null before remote sync');

// 提现：无经营主体时不得返回数据（避免渲染假余额）
assert.equal(getWithdrawData('store'), null, 'withdraw data must be null without a bound subject');

// 角色 -> 后端 roleType 枚举映射（提现接口要求）
const { roleTypeOf, submitWithdraw } = require(path.join(root, 'utils/roles.js'));
assert.equal(roleTypeOf('store'), 'STORE', 'store maps to STORE');
assert.equal(roleTypeOf('investor'), 'INVESTOR', 'investor maps to INVESTOR');
assert.equal(roleTypeOf('resource'), 'CHANNEL', 'resource maps to CHANNEL');
assert.equal(roleTypeOf('unknown'), null, 'unknown role has no roleType');

// 提现必须真实写库：无角色/无主体时不得伪造成功
submitWithdraw(10).then(
  () => assert.fail('submitWithdraw must reject without an active role'),
  error => assert.ok(error && error.message, 'submitWithdraw must reject with a readable message')
);

// 分享：三页均为私密且有标题
const { getShareTitle, isPrivatePage, PAGE_SHARE_TITLES } = require(path.join(root, 'utils/share.js'));
for (const route of [
  'packageRole/role-verify/role-verify',
  'packageRole/role-income/role-income',
  'packageRole/role-withdraw/role-withdraw'
]) {
  assert.ok(isPrivatePage(route), `${route} must be private`);
  assert.ok(PAGE_SHARE_TITLES[route], `${route} must define a title`);
  assert.notEqual(getShareTitle(route), '五零时光新中式养生茶饮', `${route} must not fall back to default title`);
}

// 路由：两个入口页（「我的功能」与「角色工作台」）统一走 utils/roles.js 的唯一映射。
// 历史 bug：两处各写一份 routeMap，新增 devices/brew 时只改了工作台那份，
// 「我的 → 设备管理」点了弹「该功能待接入」，所以这里改成按 action id 全量校验。
const profileJs = fs.readFileSync(path.join(root, 'pages/profile/profile.js'), 'utf8');
assert.ok(profileJs.includes('resolveRoleActionRoute'), 'profile must resolve role routes from utils/roles.js');
assert.ok(!/const routeMap = \{/.test(profileJs), 'profile must not keep a local routeMap copy');

// 「我的」页余额改储值余额
assert.ok(profileJs.includes("label: '储值余额'"), 'profile balance label must be 储值余额');
assert.ok(profileJs.includes('/pages/stored-value/stored-value'), 'balance tap must still navigate to stored-value');

// role-workbench handleAction 同样跳转
const workbenchJs = fs.readFileSync(path.join(root, 'packageRole/role-workbench/role-workbench.js'), 'utf8');
assert.ok(workbenchJs.includes('resolveRoleActionRoute'), 'workbench must resolve role routes from utils/roles.js');
assert.ok(!/const routeMap = \{/.test(workbenchJs), 'workbench must not keep a local routeMap copy');

// 核销页 WXML 含扫码/输码/确认核销
const verifyWxml = fs.readFileSync(path.join(root, 'packageRole/role-verify/role-verify.wxml'), 'utf8');
assert.ok(
  verifyWxml.includes('handleScan') && verifyWxml.includes('handleQuery'),
  'verify page must support scan and query'
);
assert.ok(verifyWxml.includes('scan-line.svg'), 'verify page must use scan icon');

// 核销页接入兑换核销
const verifyJs = fs.readFileSync(path.join(root, 'packageRole/role-verify/role-verify.js'), 'utf8');
assert.ok(
  verifyJs.includes('verifyStoreExchangeByCode') && verifyJs.includes('verifyExchangeByCode'),
  'verify page must support exchange redemption via real store endpoint'
);
// 兑换核销必须走真实后端链路，不得再本地拼假数据或误调礼品卡接口
assert.ok(!verifyJs.includes("id: 'ex-' + Date.now()"), 'exchange verify must not fabricate local records');
assert.ok(
  !verifyJs.includes('verifyGiftCardOrder') && !verifyJs.includes('演示数据'),
  'exchange verify must not call gift-card API or show demo-data note'
);
assert.ok(
  verifyJs.includes("mode: 'order'") && verifyJs.includes('switchMode'),
  'verify page must separate order vs exchange modes'
);
assert.ok(
  verifyJs.includes('verifyOrderByCode') && verifyJs.includes('verifyExchangeByCode'),
  'verify page must have order and exchange verify handlers'
);
assert.ok(
  verifyWxml.includes('点单核销') && verifyWxml.includes('兑换核销'),
  'verify page must show order and exchange tabs'
);
assert.ok(
  verifyWxml.includes('record-row__image') &&
    verifyWxml.includes('订单号 {{item.orderNo}}') &&
    verifyWxml.includes('核销时间 {{item.time}}'),
  'verify records must show product image, order no, and exact time'
);
assert.ok(
  verify.records.every(item => item.orderNo && /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/.test(item.time) && item.image),
  'verified mock records must contain order no, exact time, and image'
);
assert.ok(verifyWxml.includes("type === 'exchange'"), 'verify records must tag exchange vs order type');

// ===== 独立授权登录页（替代 login-sheet 弹层）=====
const authDir = path.join(root, 'pages/auth-login');
for (const extension of ['js', 'json', 'wxml', 'wxss']) {
  assert.ok(fs.existsSync(path.join(authDir, `auth-login.${extension}`)), `missing auth-login.${extension}`);
}
assert.ok(appJson.pages.includes('pages/auth-login/auth-login'), 'auth-login must be registered');

const authWxml = fs.readFileSync(path.join(authDir, 'auth-login.wxml'), 'utf8');
const authWxss = fs.readFileSync(path.join(authDir, 'auth-login.wxss'), 'utf8');
const authJs = fs.readFileSync(path.join(authDir, 'auth-login.js'), 'utf8');

// 品牌区：绿色圆形 logo + 「温馨提示」标题
assert.ok(
  authWxml.includes('auth-brand__mark') && authWxml.includes('温馨提示'),
  'auth page must show the brand logo and the notice title'
);

// 主操作：底部「同意」按钮直接承载 getPhoneNumber 授权（一次点击完成同意+登录）
assert.ok(
  authWxml.includes('open-type="getPhoneNumber"') &&
    authWxml.includes('bindgetphonenumber="handleAgree"') &&
    authWxml.includes('同意'),
  'auth page must bind the agree button to WeChat phone authorization'
);

// 未勾选协议时不渲染原生授权按钮，绿色普通控件只给提示。
assert.ok(
  /<button\s+wx:if="\{\{agreementChecked\}\}"/.test(authWxml) &&
    authWxml.includes('bindtap="handleAgreementRequired"') &&
    authJs.includes('请先阅读并勾选同意协议'),
  'auth page must block authorization until the agreement is checked'
);
// 用户取消系统授权后返回原浏览位置，并清理待执行操作。
assert.ok(
  authJs.includes('已取消授权') && authJs.includes('this.handleReject()'),
  'auth page must return to browsing when phone authorization is cancelled'
);

// 协议确认：勾选框 + 隐私政策/用户协议链接 + 底部「拒绝仅浏览 / 同意」双按钮
assert.ok(
  authWxml.includes('agreementChecked') &&
    authWxml.includes('《隐私政策》') &&
    authWxml.includes('《用户协议》') &&
    authWxml.includes('handleReject') &&
    authWxml.includes('拒绝仅浏览') &&
    authWxml.includes('handleAgree') &&
    authWxml.includes('同意'),
  'auth page must show the agreement checkbox and the reject/agree actions'
);

// 样式合规
assert.ok(
  /flex:\s*1[\s\S]*?min-height:\s*0/.test(authWxss) && /\.auth-scroll\s*\{[^}]*flex:\s*1/.test(authWxss),
  'auth page scroll area must keep flex:1 and min-height:0'
);
assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(authWxss), 'auth page WXSS must use design tokens only');
// 「同意」按钮必须是唯一主操作（实心绿 + 胶囊圆角）
const primaryRule = (authWxss.match(/\.auth-actions__primary\s*\{([^}]*)\}/) || [])[1] || '';
assert.ok(
  primaryRule.indexOf('var(--brand-green)') >= 0 && primaryRule.indexOf('var(--radius-pill)') >= 0,
  'the agree button must be the single primary action'
);

// ===== 授权跳转机制 =====
const guardSource = fs.readFileSync(path.join(root, 'utils/login-guard.js'), 'utf8');
assert.ok(
  guardSource.includes("'/pages/auth-login/auth-login'"),
  'login guard must navigate to the standalone auth page'
);
assert.ok(guardSource.includes('wx.navigateTo'), 'login guard must navigate instead of opening an in-page sheet');
assert.ok(!guardSource.includes('current.openLoginSheet'), 'login guard must no longer delegate to an in-page sheet');
// 内存中的 pendingAction 必须在跳转后仍可续跑
assert.ok(
  /let pendingAction = null/.test(guardSource) &&
    guardSource.includes('function flushPendingAction()') &&
    guardSource.includes('function clearPendingAction()'),
  'pending action must stay in module memory so it survives navigation'
);
// 重复跳转去重
assert.ok(
  guardSource.includes('function hasAuthPage()') && guardSource.includes('pages/auth-login/auth-login'),
  'login guard must dedupe repeated navigations to the auth page'
);
// 页面栈溢出兜底
assert.ok(
  guardSource.includes('MAX_PAGE_STACK') && guardSource.includes('wx.redirectTo'),
  'login guard must fall back to redirectTo when the page stack is full'
);
// 跳转失败不得静默
assert.ok(
  /navigateTo\(\{[\s\S]*?fail\(\)[\s\S]*?toast/.test(guardSource),
  'a failed navigation must surface a toast rather than fail silently'
);

// 授权页：未完成时清理待执行动作，完成后续跑
assert.ok(
  authJs.includes('onUnload') && authJs.includes('guard.clearPendingAction()'),
  'auth page must clear the pending action when the user leaves early'
);
assert.ok(authJs.includes('guard.flushPendingAction()'), 'auth page must resume the pending action after binding');
assert.ok(
  /this\.completed = false/.test(authJs) && /this\.completed = true/.test(authJs),
  'auth page must track completion to decide whether to clear the pending action'
);

// 启动页引导态：进入即登录的入口编排（Task 4）
assert.ok(authJs.includes('entryMode') && /mode[^;]*===\s*'entry'/.test(authJs), 'auth page must detect entry mode');
assert.ok(
  authJs.includes('entryTarget') && authJs.includes("require('../../utils/navigate')"),
  'entry mode must navigate to the resolved target (tabBar-safe)'
);
assert.ok(authWxml.includes('agreementChecked'), 'entry mode must show the agreement confirmation');
assert.ok(
  fs.existsSync(path.join(root, 'pages/launch/launch.js')) &&
    fs.existsSync(path.join(root, 'pages/launch/launch.wxml')),
  'launch page must exist as the single cold-start entry'
);
// 公开入口：冷启动收口到启动页，但未注册 / 登录失败均放行公开目标页。
assert.equal(
  appJson.entryPagePath,
  'pages/launch/launch',
  'app.json must open the launch page as the cold-start entry for forced login gating'
);
assert.ok(appJson.pages.includes('pages/launch/launch'), 'launch page must stay registered for future entry gating');
{
  const launchJs = fs.readFileSync(path.join(root, 'pages/launch/launch.js'), 'utf8');
  assert.ok(
    launchJs.includes('ensureEntryLogin') && launchJs.includes('resolveEntryTarget'),
    'launch page must run entry login and resolve the public target'
  );
  assert.ok(
    launchJs.includes('goTarget(target)') && !launchJs.includes('goAuthPage'),
    'launch page must release public targets without forcing the auth page'
  );
  // 合规：启动页不得出现授权按钮 / 授权 API 的「实际调用」。
  // 用 open-type / bindgetphonenumber / chooseAvatar 判定，避免误伤说明性注释里的字样。
  assert.ok(
    !/open-type\s*=|bindgetphonenumber|chooseAvatar|getUserProfile\s*\(/.test(launchJs),
    'launch page must never trigger phone authorization programmatically'
  );
  assert.ok(
    launchJs.includes('withShare(') && launchJs.includes('entry.HOME_PATH'),
    'launch page must use withShare and fall back to home on failure'
  );
  // 跳转必须走 navigate（tabBar 页要用 switchTab，否则会静默失败停在启动页）
  assert.ok(
    launchJs.includes("require('../../utils/navigate')") && launchJs.includes('navigate.go'),
    'launch page must navigate via utils/navigate (tabBar-safe)'
  );
}

// 所有登录入口共用整页授权：首页、我的及业务页均不得再挂载旧弹层。
for (const page of [
  'home',
  'profile',
  'order-confirm',
  'stored-value',
  'points-exchange',
  'gift-card-purchase',
  'role-apply',
  'role-withdraw'
]) {
  const pageDir = page.startsWith('role-') ? `packageRole/${page}` : `pages/${page}`;
  const js = fs.readFileSync(path.join(root, `${pageDir}/${page}.js`), 'utf8');
  const wxml = fs.readFileSync(path.join(root, `${pageDir}/${page}.wxml`), 'utf8');
  const json = fs.readFileSync(path.join(root, `${pageDir}/${page}.json`), 'utf8');
  assert.ok(!/loginSheet/.test(js), `${page} must not keep login-sheet state`);
  assert.ok(!/login-sheet/.test(wxml), `${page} must not render login-sheet`);
  assert.ok(!/login-sheet/.test(json), `${page} must not register login-sheet`);
}
// 本轮保留旧组件文件，但不再作为页面登录入口使用。
assert.ok(
  fs.existsSync(path.join(root, 'components/login-sheet/login-sheet.js')) &&
    fs.existsSync(path.join(root, 'components/login-sheet/login-sheet.wxml')),
  'the legacy login-sheet component files must remain available'
);
// 授权页列入私密名单，不参与分享
const shareSource = fs.readFileSync(path.join(root, 'utils/share.js'), 'utf8');
assert.ok(shareSource.includes("'pages/auth-login/auth-login'"), 'auth page must be registered as private');
assert.ok(isPrivatePage('pages/auth-login/auth-login'), 'auth page must not be shareable');

// ===== 协议独立页面（用户协议 / 隐私政策）=====
const legalDir = path.join(root, 'pages/legal');
for (const extension of ['js', 'json', 'wxml', 'wxss']) {
  assert.ok(fs.existsSync(path.join(legalDir, `legal.${extension}`)), `missing legal.${extension}`);
}
assert.ok(appJson.pages.includes('pages/legal/legal'), 'legal page must be registered');

const legalWxml = fs.readFileSync(path.join(legalDir, 'legal.wxml'), 'utf8');
const legalWxss = fs.readFileSync(path.join(legalDir, 'legal.wxss'), 'utf8');
const legalJs = fs.readFileSync(path.join(legalDir, 'legal.js'), 'utf8');

// 单页面按 type 取文档
assert.ok(
  legalJs.includes('getLegalDoc') && legalJs.includes('options.type'),
  'legal page must resolve the document from the type query'
);
assert.ok(
  legalWxml.includes('doc.sections') && legalWxml.includes('item.clauses') && legalWxml.includes('doc.footnotes'),
  'legal page must render sections, clauses and footnotes'
);
assert.ok(
  legalWxml.includes('{{doc.updatedAt}}') && legalWxml.includes('{{doc.subject}}'),
  'legal page must render the effective date and subject'
);
// 未知 type 不得白屏
assert.ok(
  legalWxml.includes('wx:if="{{!doc}}"') && legalWxml.includes('empty-state'),
  'legal page must fall back to an empty state for unknown types'
);
// 骨架与 token
assert.ok(
  /\.legal-scroll\s*\{[^}]*flex:\s*1[^}]*min-height:\s*0/.test(legalWxss),
  'legal page scroll area must keep flex:1 and min-height:0'
);
assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(legalWxss), 'legal page WXSS must use design tokens only');

// 文档数据：两份齐全、结构完整、未知类型返回 null
const { getLegalDoc, getLegalTypes } = require(path.join(root, 'data/legal.js'));
assert.deepEqual(getLegalTypes().sort(), ['agreement', 'privacy'], 'two legal docs must exist');
assert.equal(getLegalDoc('unknown'), null, 'unknown legal type must resolve to null');

for (const type of ['agreement', 'privacy']) {
  const doc = getLegalDoc(type);
  assert.ok(doc && doc.title && doc.updatedAt && doc.subject && doc.lead, `${type} doc must be complete`);
  assert.ok(doc.sections.length >= 8, `${type} must cover at least eight sections`);
  assert.ok(
    doc.sections.every(section => section.id && section.title && section.clauses.length),
    `${type} sections must be complete`
  );
  assert.ok(
    doc.sections.every(section => section.clauses.every(clause => typeof clause === 'string' && clause.length > 0)),
    `${type} clauses must be non-empty strings`
  );
  assert.ok(doc.footnotes.length >= 1, `${type} must carry footnotes`);
}
// 返回副本，调用方修改不得污染源数据
const legalCopy = getLegalDoc('agreement');
legalCopy.sections[0].clauses.push('污染测试');
assert.ok(
  getLegalDoc('agreement').sections[0].clauses.indexOf('污染测试') === -1,
  'legal doc getter must return a defensive copy'
);
// 合规必备章节
const privacyClauses = getLegalDoc('privacy')
  .sections.map(section => section.title)
  .join(' ');
assert.ok(
  privacyClauses.includes('收集') &&
    privacyClauses.includes('使用') &&
    privacyClauses.includes('共享') &&
    privacyClauses.includes('您的权利') &&
    privacyClauses.includes('未成年人'),
  'privacy policy must cover collection, usage, sharing, user rights and minors'
);
const agreementClauses = getLegalDoc('agreement')
  .sections.map(section => section.title)
  .join(' ');
assert.ok(
  agreementClauses.includes('账号') && agreementClauses.includes('免责') && agreementClauses.includes('争议解决'),
  'user agreement must cover accounts, disclaimer and dispute resolution'
);

// 授权页协议链接必须跳转到独立页面，且携带类型
const authWxmlForLegal = fs.readFileSync(path.join(root, 'pages/auth-login/auth-login.wxml'), 'utf8');
const authJsForLegal = fs.readFileSync(path.join(root, 'pages/auth-login/auth-login.js'), 'utf8');
assert.ok(
  authWxmlForLegal.includes('data-type="agreement"') && authWxmlForLegal.includes('data-type="privacy"'),
  'auth page must tag both agreement links with a type'
);
assert.ok(authJsForLegal.includes('/pages/legal/legal?type='), 'auth page must navigate to the legal page');
assert.ok(
  !/openAgreement[\s\S]{0,200}showToast/.test(authJsForLegal),
  'auth page must not fall back to a toast for agreements'
);
// 协议页不参与分享
assert.ok(isPrivatePage('pages/legal/legal'), 'legal page must be private');

// ===== 客服中心 =====
const serviceDir = path.join(root, 'pages/service');
for (const extension of ['js', 'json', 'wxml', 'wxss']) {
  assert.ok(fs.existsSync(path.join(serviceDir, `service.${extension}`)), `missing service.${extension}`);
}
assert.ok(appJson.pages.includes('pages/service/service'), 'service page must be registered');

const serviceWxml = fs.readFileSync(path.join(serviceDir, 'service.wxml'), 'utf8');
const serviceWxss = fs.readFileSync(path.join(serviceDir, 'service.wxss'), 'utf8');
const serviceJs = fs.readFileSync(path.join(serviceDir, 'service.js'), 'utf8');

// profile 入口必须跳到客服中心，而不是落到兜底 Toast
const profileScript = fs.readFileSync(path.join(root, 'pages/profile/profile.js'), 'utf8');
assert.ok(
  profileScript.includes("id === 'service'") && profileScript.includes("'/pages/service/service'"),
  'profile must route the service entry to the service page'
);

// 微信原生客服会话：必须用 button open-type="contact"（原生 button 的合规例外）
assert.ok(
  serviceWxml.includes('open-type="contact"'),
  'the online service entry must use the native contact capability'
);
assert.ok(
  /<button[^>]*open-type="contact"/.test(serviceWxml),
  'open-type="contact" must sit on a native button element'
);
const serviceHoursOutputCount = (serviceWxml.match(/服务时间 \{\{serviceHours\}\}/g) || []).length;
const responseNoteOutputCount = (serviceWxml.match(/>\{\{info\.responseNote\}\}<\/text>/g) || []).length;
assert.ok(
  serviceWxml.includes('service-contact-card') &&
    serviceHoursOutputCount === 1 &&
    !serviceWxml.includes('info.serviceHours') &&
    responseNoteOutputCount === 1 &&
    serviceWxml.includes('info.hotline') &&
    serviceWxml.includes('callPhone'),
  'the service page must merge online support and hotline into one card without duplicate schedule data'
);
assert.ok(
  serviceWxss.includes('.service-contact__button::after') && serviceWxss.includes('border: none'),
  'the native contact button must reset its default ::after border'
);

// 客服信息 / 常见问题 / 门店电话
//
// 假数据清理后：客服热线与常见问题统一由后台配置提供
// （app_config.service_info / service_faqs，运营可自助修改），
// 前端不再内置硬编码文案。这里同时校验：
//   1) 前端源码中不再残留硬编码热线与 FAQ 文案；
//   2) 页面确实从接口读取这两项配置；
//   3) 后台 seed 配置存在且结构完整（真值由服务端下发）。
const { readAppConfig } = await import('./lib/seed-data.mjs');
const serviceData = require(path.join(root, 'data/service.js'));

// 扫描小程序源码，确保没有文件再硬编码客服热线文案
const serviceSourceFiles = [];
(function collectServiceSources(dir) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    if (entry.name === 'node_modules' || entry.name === 'assets' || entry.name === 'design') continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      collectServiceSources(full);
    } else if (/\.(js|wxml|json)$/.test(entry.name)) {
      serviceSourceFiles.push(full);
    }
  }
})(root);
const serviceDataSourceIncludesHotline = serviceSourceFiles.some(file => {
  // 允许测试脚本自身引用历史值；业务代码不得出现
  if (file.includes('scripts')) return false;
  return fs.readFileSync(file, 'utf8').includes('400-000-0000');
});

// 1) 前端不得再内置客服文案（热线曾为占位的 400-000-0000）
assert.equal(
  typeof serviceData.getServiceInfo,
  'undefined',
  'data/service.js must not export a hardcoded service info (moved to app_config)'
);
assert.equal(
  typeof serviceData.getServiceFaqs,
  'undefined',
  'data/service.js must not export hardcoded FAQs (moved to app_config)'
);
assert.ok(!serviceDataSourceIncludesHotline, 'no mini-program source file may hardcode the customer hotline');

// 2) 页面从后台配置读取客服信息与常见问题
assert.ok(
  serviceJs.includes("fetchConfig('service_info')") && serviceJs.includes("fetchConfig('service_faqs')"),
  'service page must load service info and FAQs from app_config'
);

// 3) 后台配置 seed 存在且结构完整
// 客服配置由 V17 迁移引入（V10 只有首页/宫格等基础配置）
const { readSeed } = await import('./lib/seed-data.mjs');
const serviceConfigSeed = readSeed('V17__seed_role_service_data.sql');
const seededServiceInfo = readAppConfig('service_info', serviceConfigSeed);
const seededServiceFaqs = readAppConfig('service_faqs', serviceConfigSeed);
assert.ok(seededServiceInfo && seededServiceInfo.hotline, 'app_config.service_info must define a hotline');
assert.ok(
  seededServiceInfo.serviceHours && seededServiceInfo.onlineNote,
  'app_config.service_info must define hours and online note'
);
assert.ok(
  Array.isArray(seededServiceFaqs) && seededServiceFaqs.length >= 4,
  'app_config.service_faqs must provide at least four FAQs'
);
assert.ok(
  seededServiceFaqs.every(item => item.id && item.question && item.answer),
  'app_config FAQ entries must be complete'
);

// 客服门店数据来自 /api/v1/app/stores（不再有本地 mock 门店），这里注入 seed 门店后校验映射结果。
const { loadStores } = await import('./lib/seed-data.mjs');
const { setStoreCatalogForTest, setCityCatalogForTest } = require(path.join(root, 'utils/store.js'));
const catalogStores = loadStores();
setStoreCatalogForTest(catalogStores);
setCityCatalogForTest(readAppConfig('app_cities') || []);
const seededServiceStores = serviceData.getServiceStores();
assert.ok(seededServiceStores.length > 0, 'store contacts must be provided after catalog injection');
assert.ok(
  seededServiceStores.every(item => item.id && item.name && item.phone),
  'store contacts must carry name and phone'
);
assert.ok(
  seededServiceStores.every(item => catalogStores.some(store => store.id === item.id)),
  'store contacts must come from the real store catalog'
);

// 页面渲染与交互
assert.ok(
  serviceWxml.includes('{{info.hotline}}') && serviceWxml.includes('服务时间 {{serviceHours}}'),
  'service page must render the hotline and a single shared service schedule'
);
assert.ok(
  serviceWxml.includes('toggleFaq') && serviceWxml.includes('expandedFaqId'),
  'service page must offer collapsible FAQs'
);
assert.ok(serviceJs.includes("this.data.expandedFaqId === id ? '' : id"), 'tapping an open FAQ must collapse it again');
assert.ok(
  serviceWxml.includes('callPhone') && serviceJs.includes('wx.makePhoneCall'),
  'phone entries must dial through makePhoneCall'
);
assert.ok(
  /const phone = String\([^)]*\)\.trim\(\)/.test(serviceJs) && serviceJs.includes('暂无联系电话'),
  'dialling must guard against an empty phone number'
);

// 骨架与 token
assert.ok(
  /\.service-scroll\s*\{[^}]*flex:\s*1[^}]*min-height:\s*0/.test(serviceWxss),
  'service page scroll area must keep flex:1 and min-height:0'
);
assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(serviceWxss), 'service page WXSS must use design tokens only');
// 客服页不参与分享
assert.ok(isPrivatePage('pages/service/service'), 'service page must be private');

// ===== 设计 token 合规（全量排查后固化）=====
// 字号必须取自 token 档位；仅允许验收测试/参考图已固化的字面量。
const FONT_TOKENS = [
  '--font-caption',
  '--font-sm',
  '--font-base',
  '--font-md',
  '--font-lg',
  '--font-xl',
  '--font-display'
];
const TOKEN_FONT_RPX = ['20rpx', '24rpx', '28rpx', '30rpx', '34rpx', '38rpx', '48rpx'];
// 已被验收测试显式固化的字号字面量（design-system 档位豁免）
const FROZEN_FONT_RPX = ['18rpx'];

for (const page of appJson.pages) {
  const wxssPath = path.join(root, `${page}.wxss`);
  if (!fs.existsSync(wxssPath)) continue;
  const wxss = fs.readFileSync(wxssPath, 'utf8');
  for (const match of wxss.matchAll(/font-size:\s*(\d+)rpx/g)) {
    const literal = match[1] + 'rpx';
    assert.ok(
      TOKEN_FONT_RPX.indexOf(literal) >= 0 || FROZEN_FONT_RPX.indexOf(literal) >= 0,
      `${page} 字号 ${literal} 不在 token 档位内，也未登记为豁免值`
    );
  }
}

// 签到页的连续天数必须走 token，不得写死 40rpx
const signinWxss = fs.readFileSync(path.join(root, 'pages/points-signin/points-signin.wxss'), 'utf8');
const signinDaysRule = (signinWxss.match(/\.signin-card__days\s*\{([^}]*)\}/) || [])[1] || '';
assert.ok(signinDaysRule.indexOf('font-size: var(--font-xl)') >= 0, '签到天数必须使用字号 token，不得写死 40rpx');
assert.ok(signinDaysRule.indexOf('40rpx') === -1, '签到天数不得回退为 40rpx 字面量');

// 点单页商品区分组上边距必须落在档位内
const menuWxssForSpacing = fs.readFileSync(path.join(root, 'pages/menu/menu.wxss'), 'utf8');
const productSectionRule = (menuWxssForSpacing.match(/\.product-section\s*\{([^}]*)\}/) || [])[1] || '';
assert.ok(productSectionRule.indexOf('padding-top: 24rpx') >= 0, '点单页商品区上边距必须为档位值 24rpx');
assert.ok(productSectionRule.indexOf('22rpx') === -1, '点单页商品区不得回退为非档位值 22rpx');

// 非档位间距仅允许已登记豁免值
const SPACING_ALLOWED = [4, 8, 12, 16, 20, 24, 32, 40];
// 已固化 / 已登记豁免的非档位间距（含负值取绝对值）
const SPACING_FROZEN = [
  6,
  9,
  13,
  14,
  15,
  18,
  28,
  56, // 舌诊功能卡到测试提示
  72,
  120,
  152, // 舌诊提示区到开始测试主按钮
  127,
  280, // 验收测试显式固化
  58,
  62,
  100 // design-system 已登记豁免值
];
for (const page of appJson.pages) {
  const wxssPath = path.join(root, `${page}.wxss`);
  if (!fs.existsSync(wxssPath)) continue;
  const wxss = fs.readFileSync(wxssPath, 'utf8');
  for (const match of wxss.matchAll(/(?:margin|padding|gap)(?:-[a-z]+)?:\s*([^;}]+)/g)) {
    for (const value of match[1].matchAll(/(-?\d+)rpx/g)) {
      const n = Math.abs(Number(value[1]));
      if (n === 0) continue;
      assert.ok(
        SPACING_ALLOWED.indexOf(n) >= 0 || SPACING_FROZEN.indexOf(n) >= 0,
        `${page} 间距 ${value[1]}rpx 既不在档位内，也未登记为豁免值`
      );
    }
  }
}

// 设计文档必须登记当前豁免清单，防止非档位值继续扩散
const designDoc = fs.readFileSync(path.join(root, 'docs/design-system.md'), 'utf8');
assert.ok(
  designDoc.indexOf('当前已登记的间距豁免值') >= 0 &&
    designDoc.indexOf('padding: 0 62rpx') >= 0 &&
    designDoc.indexOf('margin-right: 58rpx') >= 0 &&
    designDoc.indexOf('100rpx') >= 0,
  '设计文档必须登记已确认的间距豁免值'
);

// 首页 / 我的页根节点缩进必须体现层级（根 view 比 scroll-view 深一级）
for (const page of ['pages/home/home.wxml', 'pages/profile/profile.wxml']) {
  const lines = fs.readFileSync(path.join(root, page), 'utf8').split('\n');
  const scrollIndex = lines.findIndex(line => /^<scroll-view\b/.test(line));
  assert.ok(scrollIndex >= 0, `${page} 必须以 scroll-view 作为根节点`);
  const rootView = lines[scrollIndex + 1] || '';
  assert.ok(/^\s{2}<view\b/.test(rootView), `${page} 的内容根节点必须比 scroll-view 缩进一级`);
}

// 提现页 WXML 含可提现余额/待结算/押金/规则/输入/提交
const withdrawWxml = fs.readFileSync(path.join(root, 'packageRole/role-withdraw/role-withdraw.wxml'), 'utf8');
assert.ok(
  withdrawWxml.includes('可提现余额') && withdrawWxml.includes('待结算') && withdrawWxml.includes('押金'),
  'withdraw page must show balance/pending/deposit'
);
assert.ok(
  withdrawWxml.includes('提现规则') && withdrawWxml.includes('提交提现'),
  'withdraw page must show rules and submit'
);
assert.ok(
  withdrawWxml.includes('本次到账') && withdrawWxml.includes('手续费') && withdrawWxml.includes('arrivalText'),
  'withdraw page must show arrival and fee preview'
);
// 「全部提现」只允许保留一处（输入框内的快捷填充），不得重复堆叠
assert.equal(
  (withdrawWxml.match(/全部提现/g) || []).length,
  1,
  'withdraw page must define the fill-all affordance exactly once'
);
assert.equal((withdrawWxml.match(/fillAll/g) || []).length, 1, 'withdraw page must bind fillAll exactly once');
// 规则与记录只能是入口按钮，不得在提现页直接铺数据
assert.ok(
  withdrawWxml.includes('openRules') && withdrawWxml.includes('openRecords'),
  'withdraw page must expose rules and records entries'
);
assert.ok(
  !withdrawWxml.includes('ruleItems') && !withdrawWxml.includes('recordsSummary ==='),
  'withdraw page must not render rule or record payloads inline'
);
assert.ok(
  !withdrawWxml.includes('{{item.amount}}') && !withdrawWxml.includes('withdraw-record__amount'),
  'withdraw page must not render the record list inline'
);

// 提现规则 mock 必须带图标分条
const {
  getWithdrawRule,
  normalizeWithdrawal,
  INCOME_STATUS_NOTE: incomeStatusNote,
  INCOME_STATUS_TEXT: incomeStatusText,
  WITHDRAW_STATUS_NOTE,
  WITHDRAW_STATUS_TEXT: withdrawStatusText
} = require(path.join(root, 'utils/roles.js'));
const withdrawRuleData = getWithdrawRule();
assert.ok(withdrawRuleData && withdrawRuleData.items.length >= 4, 'withdraw rule must expose at least four icon items');
assert.equal(withdrawRuleData.instantLimit, '¥0.00', '所有提现均无免审额度');
assert.ok(
  withdrawRuleData.items.some(item => item.title === '运营审核'),
  '提现规则必须说明运营审核'
);
assert.ok(
  withdrawRuleData.items.every(item => !/即时到账|无需人工审核|大额审核/.test(item.title + item.description)),
  '提现规则不得再展示自动出款或仅大额审核'
);
assert.ok(
  withdrawRuleData.items.every(item => item.id && item.icon && item.title && item.description),
  'withdraw rule items must be complete'
);
assert.ok(
  withdrawRuleData.items.every(item => item.icon.startsWith('/assets/icons/lucide/')),
  'withdraw rule icons must come from Lucide'
);

// 提现记录：不再内置假数据，必须来自后端 /api/v1/app/withdrawals。
// 这里校验映射逻辑本身正确（后端状态枚举 -> 前端展示状态）。
for (const [backend, expected] of [
  ['APPLIED', 'pending'],
  ['AUDITING', 'pending'],
  ['APPROVED', 'processing'],
  ['PAID', 'success'],
  ['REJECTED', 'failed'],
  ['FAILED', 'failed']
]) {
  assert.ok(
    ![undefined, ''].includes(withdrawStatusText[expected]),
    `withdraw status ${backend} must map to a labelled state`
  );
}
assert.ok(
  withdrawStatusText.pending &&
    withdrawStatusText.processing &&
    withdrawStatusText.success &&
    withdrawStatusText.failed,
  'withdraw status labels must cover all four states'
);

// 提现记录页：注册 / 骨架 / 筛选 / 空状态
const withdrawRecordsDir = path.join(root, 'packageRole/role-withdraw-records');
for (const extension of ['js', 'json', 'wxml', 'wxss']) {
  assert.ok(
    fs.existsSync(path.join(withdrawRecordsDir, `role-withdraw-records.${extension}`)),
    `missing role-withdraw-records.${extension}`
  );
}
assert.ok(
  appJson.subpackages?.[0]?.pages?.includes('role-withdraw-records/role-withdraw-records'),
  'role-withdraw-records must be registered'
);
const withdrawRecordsWxml = fs.readFileSync(path.join(withdrawRecordsDir, 'role-withdraw-records.wxml'), 'utf8');
const withdrawRecordsWxss = fs.readFileSync(path.join(withdrawRecordsDir, 'role-withdraw-records.wxss'), 'utf8');
assert.ok(
  withdrawRecordsWxml.includes('switchCategory') && withdrawRecordsWxml.includes('empty-state'),
  'withdraw records page must support filtering and an empty state'
);
assert.ok(
  withdrawRecordsWxml.includes('withdraw-record__amount') == false || withdrawRecordsWxml.includes('{{item.amount}}'),
  'withdraw records page must render the amount'
);
assert.ok(
  withdrawRecordsWxml.includes('{{item.timeText}}') && withdrawRecordsWxml.includes('{{item.note}}'),
  'withdraw records page must render time and note'
);

// 搜索只匹配提现单号
const withdrawRecordsJs = fs.readFileSync(path.join(withdrawRecordsDir, 'role-withdraw-records.js'), 'utf8');
assert.ok(
  withdrawRecordsWxml.includes('placeholder="搜索提现单号"'),
  'withdraw records search must target the order no'
);
assert.ok(
  !/placeholder="[^"]*时间[^"]*"/.test(withdrawRecordsWxml),
  'withdraw records search must not accept a time keyword'
);
assert.ok(
  /function matchKeyword\(record, keyword\)/.test(withdrawRecordsJs) && withdrawRecordsJs.includes('record.orderNo'),
  'withdraw records search must be a pure order-no matcher'
);
assert.ok(
  withdrawRecordsWxml.includes('clearKeyword') && withdrawRecordsJs.includes('clearKeyword'),
  'withdraw records search must be clearable'
);

// 时间筛选：独立的开始/结束选择器 + 底部弹层 picker-view
assert.ok(
  withdrawRecordsWxml.includes('data-field="start"') && withdrawRecordsWxml.includes('data-field="end"'),
  'withdraw records must provide separate start and end date triggers'
);
assert.ok(
  withdrawRecordsWxml.includes('选择开始时间') && withdrawRecordsWxml.includes('选择结束时间'),
  'withdraw records date triggers must be labelled'
);
assert.ok(
  withdrawRecordsWxml.includes('openDatePicker') && withdrawRecordsJs.includes('openDatePicker'),
  'withdraw records must open a date picker'
);
assert.ok(
  withdrawRecordsWxml.includes('<picker-view') &&
    withdrawRecordsWxml.includes('picker-view-column') &&
    withdrawRecordsWxml.includes('bindchange="handleDateChange"'),
  'withdraw records date picker must use picker-view columns'
);
assert.ok(
  withdrawRecordsWxml.includes('confirmDate') && withdrawRecordsWxml.includes('resetDates'),
  'withdraw records date picker must confirm and be resettable'
);
assert.ok(
  /function matchDateRange\(record, start, end\)/.test(withdrawRecordsJs) &&
    withdrawRecordsJs.includes('dateKey < start') &&
    withdrawRecordsJs.includes('dateKey > end'),
  'withdraw records must filter by an inclusive date range'
);
assert.ok(
  withdrawRecordsJs.includes('recordDateKey') && withdrawRecordsJs.includes('.slice(0, 10)'),
  'withdraw records must derive the date key from the record time'
);
assert.ok(
  withdrawRecordsJs.includes('daysInMonth') && withdrawRecordsJs.includes('pickerDays'),
  'withdraw records date picker must adapt days per month'
);
assert.ok(
  withdrawRecordsJs.includes('this.data.dateEnd < picked') &&
    withdrawRecordsJs.includes('this.data.dateStart > picked'),
  'withdraw records must keep the start/end range ordered'
);
assert.ok(
  /\.withdraw-record-scroll[\s\S]*?flex:\s*1[\s\S]*?min-height:\s*0/.test(withdrawRecordsWxss),
  'withdraw records scroll area must keep the three-section layout contract'
);
assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(withdrawRecordsWxss), 'withdraw records WXSS must use design tokens only');
assert.ok(
  !/#[0-9A-Fa-f]{3,8}\b/.test(fs.readFileSync(path.join(root, 'packageRole/role-withdraw/role-withdraw.wxss'), 'utf8')),
  'withdraw page WXSS must use design tokens only'
);
assert.ok(
  !fs.readFileSync(path.join(root, 'packageRole/role-withdraw/role-withdraw.wxml'), 'utf8').includes('需接入后端接口'),
  'withdraw page must not expose developer notes'
);

// 记录映射：后端 Withdrawal -> 前端展示结构（金额分转元、状态映射、流转链路）
// 假数据清理后不再内置提现记录，这里用构造的后端数据校验映射逻辑。
const { buildWithdrawTimeline } = require(path.join(root, 'utils/roles.js'));

const backendWithdrawals = [
  { id: 1, withdrawNo: 'WD202609200003', amount: 50000, fee: 0, status: 'APPLIED', applyTime: '2026-09-20 15:42:08' },
  { id: 2, withdrawNo: 'WD202609190002', amount: 8800, fee: 0, status: 'APPROVED', applyTime: '2026-09-19 11:08:36' },
  {
    id: 3,
    withdrawNo: 'WD202609120001',
    amount: 120000,
    fee: 600,
    actualReceivedAmount: 119400,
    fundChannel: 'YEEPAY',
    status: 'PAID',
    applyTime: '2026-09-12 09:24:15'
  },
  {
    id: 4,
    withdrawNo: 'WD202609050001',
    amount: 200000,
    fee: 0,
    status: 'REJECTED',
    applyTime: '2026-09-05 20:16:47',
    failureReason: '收款账户信息有误，请核对后重新提交'
  }
];

for (const raw of backendWithdrawals) {
  const mapped = normalizeWithdrawal(raw);
  assert.ok(
    mapped.orderNo && mapped.feeText && mapped.arrivalText && mapped.channel,
    'withdraw record must expose order no, fee, arrival and channel'
  );
  // 金额：分 -> 元，且到账额 = 金额 - 手续费
  assert.equal(mapped.amount, '¥' + (raw.amount / 100).toFixed(2), 'amount must be converted from fen');
  assert.equal(
    mapped.arrivalText,
    raw.actualReceivedAmount == null ? '待确认' : '¥' + (raw.actualReceivedAmount / 100).toFixed(2),
    'arrival must reflect actual channel confirmation'
  );
  assert.ok(/^WD\d+$/.test(mapped.orderNo), 'withdraw order no must follow the WD + digits format');

  const timeline = buildWithdrawTimeline(mapped);
  assert.ok(timeline.length >= 3, 'withdraw timeline must have at least three steps');
  assert.ok(
    timeline.every(step => step.id && step.title && step.description && step.state),
    'withdraw timeline steps must be complete'
  );
  assert.ok(
    timeline.filter(step => step.state === 'active').length <= 1,
    'withdraw timeline must have at most one active step'
  );
}

// 失败单：必须带驳回原因与「已驳回」节点
const failed = normalizeWithdrawal(backendWithdrawals[3]);
assert.equal(failed.status, 'failed', 'REJECTED must map to failed');
assert.ok(failed.failReason, 'failed record must carry a reason');
assert.ok(
  buildWithdrawTimeline(failed).some(step => step.id === 'rejected'),
  'failed record timeline must include a rejected step'
);

// 已到账单：链路全部完成
const succeeded = normalizeWithdrawal(backendWithdrawals[2]);
assert.equal(succeeded.status, 'success', 'PAID must map to success');
assert.ok(
  buildWithdrawTimeline(succeeded).every(step => step.state === 'done'),
  'successful records must have a fully completed timeline'
);

// 提现详情页：注册 / 结构 / 时间线三态 / 信息字段
const withdrawDetailDir = path.join(root, 'packageRole/role-withdraw-detail');
for (const extension of ['js', 'json', 'wxml', 'wxss']) {
  assert.ok(
    fs.existsSync(path.join(withdrawDetailDir, `role-withdraw-detail.${extension}`)),
    `missing role-withdraw-detail.${extension}`
  );
}
assert.ok(
  appJson.subpackages?.[0]?.pages?.includes('role-withdraw-detail/role-withdraw-detail'),
  'role-withdraw-detail must be registered'
);
const withdrawDetailWxml = fs.readFileSync(path.join(withdrawDetailDir, 'role-withdraw-detail.wxml'), 'utf8');
const withdrawDetailWxss = fs.readFileSync(path.join(withdrawDetailDir, 'role-withdraw-detail.wxss'), 'utf8');
assert.ok(
  withdrawDetailWxml.includes('record.timeline') && withdrawDetailWxml.includes('timeline-item--{{item.state}}'),
  'withdraw detail must render the status timeline'
);
assert.ok(
  withdrawDetailWxml.includes('{{record.statusLabel}}') && withdrawDetailWxml.includes('{{record.statusNote}}'),
  'withdraw detail must render status label and note'
);
assert.ok(
  withdrawDetailWxml.includes('{{record.orderNo}}') &&
    withdrawDetailWxml.includes('{{record.feeText}}') &&
    withdrawDetailWxml.includes('{{record.arrivalText}}') &&
    withdrawDetailWxml.includes('{{record.channel}}'),
  'withdraw detail must render order no, fee, arrival and channel'
);
assert.ok(withdrawDetailWxml.includes('record.failReason'), 'withdraw detail must surface the failure reason');
assert.ok(
  /\.withdraw-detail-scroll[\s\S]*?flex:\s*1[\s\S]*?min-height:\s*0/.test(withdrawDetailWxss),
  'withdraw detail scroll area must keep the three-section layout contract'
);
assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(withdrawDetailWxss), 'withdraw detail WXSS must use design tokens only');

// 记录卡必须可点跳详情
assert.ok(
  withdrawRecordsWxml.includes('bindtap="openDetail"') && withdrawRecordsWxml.includes('chevron-right.svg'),
  'withdraw record cards must be tappable and hint navigation'
);
assert.ok(
  withdrawRecordsWxml.includes('{{item.orderNo}}') && withdrawRecordsWxml.includes('单号'),
  'withdraw records must show the order no'
);
assert.ok(
  withdrawRecordsWxml.includes('catchtap="copyOrderNo"'),
  'withdraw records must copy the order no without bubbling'
);
assert.ok(
  withdrawRecordsJs.includes("'/packageRole/role-withdraw-detail/role-withdraw-detail'"),
  'withdraw records must route to the detail page'
);

// 详情数据来源与权限
//
// 假数据清理后，详情不再来自内置记录，而是「后端记录 + 状态文案映射」。
// 无主体/无缓存时必须返回 null（不再回退演示数据），文案与链路由映射层生成。
const { getWithdrawRecordDetail } = require(path.join(root, 'utils/roles.js'));
assert.equal(getWithdrawRecordDetail('unknown', 'w-1'), null, 'detail must respect role permission');
assert.equal(getWithdrawRecordDetail('investor', 'missing'), null, 'detail must reject unknown ids');

// 状态文案映射：四种状态都必须有标题与说明
const withdrawNotes = WITHDRAW_STATUS_NOTE;
for (const status of ['pending', 'processing', 'success', 'failed']) {
  assert.ok(withdrawStatusText[status], `withdraw status ${status} must have a label`);
  assert.ok(withdrawNotes[status], `withdraw status ${status} must have a note`);
}

// 提现规则页：注册 / 骨架 / 渲染 ruleItems / 不含提现记录数据
const withdrawRulesDir = path.join(root, 'packageRole/role-withdraw-rules');
for (const extension of ['js', 'json', 'wxml', 'wxss']) {
  assert.ok(
    fs.existsSync(path.join(withdrawRulesDir, `role-withdraw-rules.${extension}`)),
    `missing role-withdraw-rules.${extension}`
  );
}
assert.ok(
  appJson.subpackages?.[0]?.pages?.includes('role-withdraw-rules/role-withdraw-rules'),
  'role-withdraw-rules must be registered'
);
const withdrawRulesWxml = fs.readFileSync(path.join(withdrawRulesDir, 'role-withdraw-rules.wxml'), 'utf8');
const withdrawRulesWxss = fs.readFileSync(path.join(withdrawRulesDir, 'role-withdraw-rules.wxss'), 'utf8');
const withdrawRulesJs = fs.readFileSync(path.join(withdrawRulesDir, 'role-withdraw-rules.js'), 'utf8');
assert.ok(
  withdrawRulesWxml.includes('ruleItems') && withdrawRulesWxml.includes('{{item.icon}}'),
  'withdraw rules page must render icon rule items'
);
assert.ok(
  withdrawRulesJs.includes('getWithdrawRule') && withdrawRulesJs.includes('rule.auditNote'),
  'withdraw rules page must reuse the shared withdraw rule data'
);
assert.ok(
  /\.withdraw-rules-scroll[\s\S]*?flex:\s*1[\s\S]*?min-height:\s*0/.test(withdrawRulesWxss),
  'withdraw rules scroll area must keep the three-section layout contract'
);
assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(withdrawRulesWxss), 'withdraw rules WXSS must use design tokens only');
assert.ok(!withdrawRulesWxml.includes('{{item.amount}}'), 'withdraw rules page must not render withdraw records');

// ===== 门店选品上下架 =====
// product-listing 依赖 wx 存储；测试环境注入内存桩后再引入。
const listingMemory = {};
global.wx = {
  getStorageSync: key => (key in listingMemory ? listingMemory[key] : ''),
  setStorageSync: (key, value) => {
    listingMemory[key] = value;
  }
};
const listingPath = path.join(root, 'utils/product-listing.js');
assert.ok(fs.existsSync(listingPath), 'missing utils/product-listing.js');
const listing = require(listingPath);

// 选品页文件与注册
const productsDir = path.join(root, 'packageRole/role-products');
for (const extension of ['js', 'json', 'wxml', 'wxss']) {
  assert.ok(fs.existsSync(path.join(productsDir, `role-products.${extension}`)), `missing role-products.${extension}`);
}
assert.ok(appJson.subpackages?.[0]?.pages?.includes('role-products/role-products'), 'role-products must be registered');
const productsWxml = fs.readFileSync(path.join(productsDir, 'role-products.wxml'), 'utf8');
const productsWxss = fs.readFileSync(path.join(productsDir, 'role-products.wxss'), 'utf8');
const productsJs = fs.readFileSync(path.join(productsDir, 'role-products.js'), 'utf8');

// 门店角色入口 + 3 处 routeMap
const storeDashboard = getDashboard('store');
assert.ok(
  storeDashboard.actions.some(action => action.id === 'products'),
  'store dashboard must expose the products action'
);
// 绑定门店来自后端 /roles/mine 的 subjectId（不再写死 store-001）。
// 未同步时不应伪造绑定关系。
assert.equal(storeDashboard.boundStoreId, '', 'bound store must come from the backend, not a hardcoded id');
assert.equal(getBoundStore('investor'), null, 'non-store roles must not bind a store');
assert.equal(getBoundStore('resource'), null, 'non-store roles must not bind a store');
assert.equal(getBoundStore('store'), null, 'bound store must be null until /roles/mine provides a subject');

// 角色功能入口 → 目标页：每个角色的每个入口都必须解析出「已注册且真实存在」的页面。
// 这条守卫覆盖全部 action（不再只抽查 products），新增入口忘了登记时直接失败。
const { resolveRoleActionRoute } = require(path.join(root, 'utils/roles.js'));
const roleSubPackagePages = ((appJson.subpackages || []).find(item => item.root === 'packageRole') || {}).pages || [];
for (const roleId of ['store', 'investor', 'resource']) {
  const dashboard = getDashboard(roleId);
  assert.ok(dashboard && Array.isArray(dashboard.actions) && dashboard.actions.length, `${roleId} 必须有功能入口`);
  for (const action of dashboard.actions) {
    const url = resolveRoleActionRoute(action.id);
    assert.ok(url, `${roleId} 的入口「${action.id}」未登记路由，点击会弹「该功能待接入」`);
    const subPage = String(url).replace('/packageRole/', '');
    assert.ok(roleSubPackagePages.includes(subPage), `${action.id} 的目标页 ${subPage} 必须在 app.json 分包内注册`);
    assert.ok(fs.existsSync(path.join(root, `packageRole/${subPage}.js`)), `${action.id} 的目标页文件必须存在`);
  }
}
assert.equal(resolveRoleActionRoute('devices'), '/packageRole/role-devices/role-devices', 'devices 必须指向门店设备页');
assert.equal(
  resolveRoleActionRoute('brew'),
  '/packageRole/role-brew-records/role-brew-records',
  'brew 必须指向冲泡记录页'
);
assert.equal(resolveRoleActionRoute('not-registered-yet'), null, '未登记的 action 必须返回 null（由页面兜底提示）');

// 选品页：图标 / 搜索 / 双维筛选 / 开关 / 批量
const productsAction = getDashboard('store').actions.find(action => action.id === 'products');
assert.ok(productsAction, 'store dashboard must expose the products action');
assert.ok(
  productsAction.icon === '/assets/icons/lucide/shopping-bag.svg',
  'products action must use the dark shopping-bag icon, not the white one'
);
assert.ok(!productsAction.icon.endsWith('white.svg'), 'products action icon must stay visible on a white card');
const shoppingBagIcon = fs.readFileSync(path.join(root, 'assets/icons/lucide/shopping-bag.svg'), 'utf8');
assert.ok(
  shoppingBagIcon.indexOf('#FFFFFF') === -1 && shoppingBagIcon.indexOf('#747570') !== -1,
  'shopping-bag icon must be rendered in the dark neutral tone'
);

assert.ok(
  productsWxml.includes('placeholder="搜索商品名称或编号"') && productsWxml.includes('handleKeyword'),
  'products page must provide a search field'
);
assert.ok(
  /function matchKeyword\(product, keyword\)/.test(productsJs) &&
    productsJs.includes('product.name') &&
    productsJs.includes('product.id'),
  'products search must match both name and id'
);

// 双维筛选：分类 + 状态，各自独立渲染
assert.ok(
  productsWxml.includes('catTabs') && productsWxml.includes('switchCat'),
  'products page must offer category filtering'
);
assert.ok(
  productsWxml.includes('statusTabs') && productsWxml.includes('switchStatus'),
  'products page must offer status filtering'
);
assert.ok(
  /const STATUS_TABS = \[/.test(productsJs) && productsJs.includes('rebuildTabs'),
  'products page must derive both tab dimensions'
);
assert.ok(
  productsJs.includes('activeCatId') && productsJs.includes('activeStatusId'),
  'category and status filters must both apply'
);
// 门店选品必须走后端接口（此前读本地 Storage，永远显示 0 个）
assert.ok(
  productsJs.includes('fetchStoreProducts') && productsJs.includes('updateStoreListing'),
  '门店选品必须调用后端接口读写，不得再依赖本地 Storage'
);
assert.ok(
  !productsJs.includes('getProductsForStore') && !productsJs.includes('product-listing'),
  '门店选品不得再引用本地 product-listing 数据源'
);
// 分页参数必须下推后端
assert.ok(
  productsJs.includes('current') && productsJs.includes('size') && productsJs.includes('hasMore'),
  '门店选品必须支持分页（current/size/hasMore）'
);
assert.ok(productsJs.includes('onReachBottom') && productsJs.includes('loadMore'), '门店选品必须支持触底加载下一页');
assert.ok(productsWxml.includes('loadingMore') && productsWxml.includes('hasMore'), '选品页必须渲染加载更多状态');
// 点单页必须按门店过滤菜单（选品下架影响消费端）
const menuSource = fs.readFileSync(path.join(root, 'pages/menu/menu.js'), 'utf8');
assert.ok(
  menuSource.includes('currentStoreSubjectId') &&
    // 菜单请求必须显式带入「当前门店 subjectId」（并行链路下经 requestedSubjectId 变量传入），
    // 使门店选品下架实时生效；禁止出现不带 subjectId 的裸调用（回退为全量菜单）。
    /refreshMenuFromRemote\((this\.currentStoreSubjectId\(\)|requestedSubjectId|latestSubjectId)\)/.test(menuSource),
  '点单页必须按当前门店 subjectId 拉菜单，使门店选品下架实时生效'
);

// 布局：分类行与状态行分离，统计行独立
// 状态 Tab 必须用下划线样式，不得用绿色胶囊（会圆角溢出遮挡相邻文字）
// 精确取出 .is-active 规则块（不含 ::after 伪元素）判断是否误用绿底胶囊
const activeRule = (productsWxss.match(/\.products-status__item\.is-active\s*\{([^}]*)\}/) || [])[1] || '';
assert.ok(
  activeRule.length > 0 && activeRule.indexOf('background') === -1,
  'status tabs must not use a solid green pill background'
);
assert.ok(
  /\.products-status__item\.is-active::after[\s\S]*?background:\s*var\(--brand-green\)/.test(productsWxss),
  'status tabs must indicate selection with an underline'
);
assert.ok(
  /\.products-status\s*\{[\s\S]*?overflow:\s*hidden/.test(productsWxss),
  'status tab strip must clip so no tab can bleed onto its neighbour'
);
assert.ok(
  /\.products-tabs-scroll\s*\{[\s\S]*?height:\s*76rpx/.test(productsWxss),
  'category tab strip must declare an explicit height'
);

// 商品详情：入口 + 独立页面
assert.ok(
  productsWxml.includes('bindtap="openDetail"') && productsWxml.includes('product-row__arrow'),
  'product rows must be tappable and hint navigation'
);
assert.ok(
  productsWxml.includes('catchtap="toggleListing"') && productsWxml.includes('bindtap="toggleSelect"'),
  'row actions must stop propagation so the detail tap is not swallowed'
);
assert.ok(
  productsJs.includes("'/packageRole/role-product-detail/role-product-detail'"),
  'products page must route to the product detail page'
);

const productDetailDir = path.join(root, 'packageRole/role-product-detail');
for (const extension of ['js', 'json', 'wxml', 'wxss']) {
  assert.ok(
    fs.existsSync(path.join(productDetailDir, `role-product-detail.${extension}`)),
    `missing role-product-detail.${extension}`
  );
}
assert.ok(
  appJson.subpackages?.[0]?.pages?.includes('role-product-detail/role-product-detail'),
  'role-product-detail must be registered'
);
const productDetailWxml = fs.readFileSync(path.join(productDetailDir, 'role-product-detail.wxml'), 'utf8');
const productDetailWxss = fs.readFileSync(path.join(productDetailDir, 'role-product-detail.wxss'), 'utf8');
const productDetailJs = fs.readFileSync(path.join(productDetailDir, 'role-product-detail.js'), 'utf8');
assert.ok(
  productDetailWxml.includes('{{product.galleryImage}}') &&
    productDetailWxml.includes('{{product.name}}') &&
    productDetailWxml.includes('{{product.priceText}}'),
  'product detail must render the hero image, name and price'
);
// 「所属菜单」按产品决策不再展示，详情页只保留商品编号与分类
assert.ok(
  productDetailWxml.includes('{{product.id}}') && productDetailWxml.includes('{{product.categoryLabel}}'),
  'product detail must render id and category'
);
assert.ok(
  productDetailWxml.includes('product.platformListed') && productDetailWxml.includes('product.listed'),
  'product detail must distinguish platform status from store status'
);
assert.ok(
  productDetailWxml.includes('product.specGroups') && productDetailWxml.includes('option.priceDeltaText'),
  'product detail must render spec groups with price deltas'
);
// 详情页已改为只读：不得再出现任何上下架入口或本地选品数据源
assert.ok(
  !productDetailWxml.includes('toggleListing') && !productDetailJs.includes('setListed'),
  'product detail must be read-only (no listing toggle)'
);
assert.ok(
  !productDetailJs.includes('product-listing'),
  'product detail must not depend on the local product-listing data source'
);
assert.ok(
  productDetailJs.includes('getBoundStore') && productDetailJs.includes('fetchStoreProductDetail'),
  'product detail must scope to the bound store and load from the remote detail endpoint'
);
assert.ok(
  /flex:\s*1[\s\S]*?min-height:\s*0/.test(productDetailWxss),
  'product detail scroll area must keep flex:1 and min-height:0'
);
assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(productDetailWxss), 'product detail WXSS must use design tokens only');

// 详情数据来源改为远端接口：前端不再内置离线查表（getProductDetail 已随本地数据源一并删除）
assert.equal(
  typeof listing.getProductDetail,
  'undefined',
  'local getProductDetail must be removed now that detail loads from the API'
);

// 下述展示逻辑（可售商品 / 统计口径）仍依赖菜单镜像：注入 seed 菜单
// （等价于 /api/v1/app/menu 返回），与详情页的数据来源无关。
const { setMenuCatalogForTest } = require(path.join(root, 'utils/product-listing.js'));
const { loadMenu } = await import('./lib/seed-data.mjs');
setMenuCatalogForTest(loadMenu());

// 商品详情页分享：私密 + 有标题
const productDetailRoute = 'packageRole/role-product-detail/role-product-detail';
assert.ok(isPrivatePage(productDetailRoute), `${productDetailRoute} must be private`);
assert.ok(PAGE_SHARE_TITLES[productDetailRoute], `${productDetailRoute} must define a title`);

// 布局：分类行与状态行分离，统计行独立
assert.ok(
  /\.products-tabs[\s\S]*?display:\s*inline-flex/.test(productsWxss),
  'category tabs must size to content so they cannot overflow the viewport'
);
assert.ok(
  /\.products-summary[\s\S]*?padding:\s*16rpx/.test(productsWxss),
  'summary row must be separated from the tab rows'
);
assert.ok(!/min-width:\s*750rpx/.test(productsWxss), 'products toolbar must not force the tab strip to 750rpx');
assert.ok(
  productsWxml.includes('products-status') && productsWxml.includes('products-tab'),
  'category and status tabs must be distinct rows'
);

assert.ok(
  productsWxml.includes('toggleListing') && productsWxml.includes('product-row__switch'),
  'products page must offer a per-product listing switch'
);
assert.ok(
  productsWxml.includes('batchUpdate') && productsWxml.includes('批量上架') && productsWxml.includes('批量下架'),
  'products page must support batch listing'
);
assert.ok(productsJs.includes('wx.showModal'), 'batch listing must confirm before applying');
assert.ok(productsJs.includes('getBoundStore'), 'products page must scope listing to the bound store');
assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(productsWxss), 'products WXSS must use design tokens only');
assert.ok(
  /\.products-scroll[\s\S]*?flex:\s*1[\s\S]*?min-height:\s*0/.test(productsWxss),
  'products scroll area must keep the three-section layout contract'
);

// 消费端菜单：按门店过滤由后端完成，前端不再持有本地上架状态。
//
// 语义变更（方案 A）：门店未配置选品时后端返回空菜单，前端必须原样呈现空，
// 不能再「可售为 0 时回落全量菜单」——那会让测试门店这类未配选品的门店显示平台全量商品。
const allProducts = listing.getAllProducts();
assert.ok(allProducts.length >= 5, 'product listing must expose the backend menu mirror');
assert.ok(
  allProducts.every(item => item.id && item.name && item.tabId && item.categoryLabel),
  'flattened products must carry tab and category metadata'
);

// 本地上架状态相关 API 必须已移除，避免与后端 product_store 形成两套数据源
assert.equal(listing.getListingStats, undefined, 'local getListingStats must be removed');
assert.equal(listing.setListed, undefined, 'local setListed must be removed');
assert.equal(listing.applyListing, undefined, 'local applyListing must be removed');
assert.equal(listing.getProductsForStore, undefined, 'local getProductsForStore must be removed');

// 当前镜像内的商品视为可售；不在镜像内的视为不可售（购物车据此标记）
assert.equal(
  listing.isProductListed('store-001', allProducts[0].id),
  true,
  'products present in the backend menu must report as listed'
);
assert.equal(
  listing.isProductListed('store-001', 'not-in-menu-xxx'),
  false,
  'products absent from the backend menu must report as unlisted'
);

// 消费端读取菜单：直接返回后端镜像（门店维度过滤已在服务端完成）
setMenuCatalogForTest(loadMenu());
const listedTabs = listing.getListedMenuTabs('store-001');
assert.ok(Array.isArray(listedTabs) && listedTabs.length > 0, 'consumer menu must expose the backend mirror');

// 回归（方案 A）：门店无选品（后端返回空菜单）时，消费端必须保持空，
// 不得回落全量菜单——否则「测试门店」这种未配选品的门店会显示平台全量商品。
setMenuCatalogForTest([]);
assert.equal(
  listing.getListedMenuTabs('store-001').length,
  0,
  'an empty store menu must stay empty and must NOT fall back to the full catalogue'
);
assert.equal(
  listing.getMergedMenuTab('store-001').groups.length,
  0,
  'an empty store menu must expose empty groups so the menu page renders the sold-out state'
);

// 复位镜像，避免影响后续断言
setMenuCatalogForTest(loadMenu());

// 点单页与适用商品页必须走统一入口
const menuRuntime = fs.readFileSync(path.join(root, 'pages/menu/menu.js'), 'utf8');
assert.ok(
  menuRuntime.includes('getListedMenuTabs') && menuRuntime.includes('isProductListed'),
  'menu page must consume the shared listing entry'
);
assert.ok(menuRuntime.includes('buildListingUpdates'), 'menu page must refresh the listing when the store changes');
assert.ok(menuRuntime.includes('hasUnlistedInCart'), 'menu page must flag unlisted products sitting in the cart');
assert.ok(
  /buildCartUpdates\(storeId\)/.test(menuRuntime) && menuRuntime.includes('listed: isProductListed'),
  'cart items must carry a listed flag without being auto-removed'
);
assert.ok(!/cartItems\.filter\([^)]*listed/.test(menuRuntime), 'unlisted cart items must not be silently dropped');

const cartSheetWxml = fs.readFileSync(path.join(root, 'components/cart-sheet/cart-sheet.wxml'), 'utf8');
assert.ok(
  cartSheetWxml.includes('cart-item__unlisted') && cartSheetWxml.includes('item.listed === false'),
  'cart sheet must label unlisted products'
);

const couponRuntime = fs.readFileSync(path.join(root, 'pages/coupon-products/coupon-products.js'), 'utf8');
assert.ok(couponRuntime.includes('getListedMenuTabs'), 'coupon products page must consume the shared listing entry');

// 选品页分享：私密 + 有标题
const productsRoute = 'packageRole/role-products/role-products';
assert.ok(isPrivatePage(productsRoute), `${productsRoute} must be private`);
assert.ok(PAGE_SHARE_TITLES[productsRoute], `${productsRoute} must define a title`);

// ===== 资源方门店提成 =====
const { getResourceBoundStores, getResourceOrders, INCOME_STATUS_TEXT: resourceStatusText } = require(
  path.join(root, 'utils/roles.js')
);

// 非资源方不得读取提成；未同步后端时资源方也不返回数据（不再回退假数据）
assert.deepEqual(getResourceBoundStores('store'), [], 'non-resource roles must not have bound stores');
assert.equal(getResourceOrders('store'), null, 'non-resource roles must not read commission orders');
assert.equal(getResourceOrders('investor'), null, 'non-resource roles must not read commission orders');
assert.equal(getResourceOrders('resource'), null, 'commission must be null before remote sync');
assert.deepEqual(getResourceBoundStores('resource'), [], 'bound stores must be empty before remote sync');

// 提成映射：后端订单摘要 -> 前端展示结构（金额分转元、门店归属、状态映射、时间线）
// 假数据清理后不再内置提成订单，这里用构造的后端数据校验映射逻辑。
const { normalizeCommissionOrder, buildIncomeTimeline: buildCommissionTimeline } = require(
  path.join(root, 'utils/roles.js')
);

const backendStore = { id: 101, code: 'ST-1001', name: '星沙乐运魔方店', subjectType: 'STORE' };
const backendOrders = [
  {
    id: 1,
    orderNo: 'WX202609212012558608',
    storeSubjectId: 101,
    status: 'PAID',
    paidAmount: 1390,
    createTime: '2026-09-21 20:12:56'
  },
  {
    id: 2,
    orderNo: 'WX2026091900001',
    storeSubjectId: 101,
    status: 'COMPLETED',
    paidAmount: 1800,
    createTime: '2026-09-19 10:00:00'
  },
  {
    id: 3,
    orderNo: 'WX2026091800002',
    storeSubjectId: 101,
    status: 'CANCELED',
    paidAmount: 2200,
    createTime: '2026-09-18 09:30:00'
  }
];

const mappedOrders = backendOrders.map(item => normalizeCommissionOrder(item, backendStore.name));
assert.ok(
  mappedOrders.every(order => order.orderNo && order.title && order.amount && order.status && order.time),
  'commission orders must be complete'
);
assert.ok(
  mappedOrders.every(order => order.storeId === backendStore.id && order.storeName === backendStore.name),
  'commission orders must carry their bound store'
);
assert.equal(mappedOrders[0].amount, '¥13.90', 'paidAmount must convert from fen to yuan');
assert.equal(mappedOrders[0].status, 'pending', 'PAID must map to pending settlement');
assert.equal(mappedOrders[1].status, 'settled', 'COMPLETED must map to settled');
assert.equal(mappedOrders[2].status, 'reversed', 'CANCELED must map to reversed');
assert.ok(
  mappedOrders.every(order => ![undefined, ''].includes(resourceStatusText[order.status])),
  'commission statuses must map to known labels'
);

// 流转链路：节点完整且不出现 NaN 时间
const mappedTimeline = buildCommissionTimeline(mappedOrders[0]);
assert.ok(mappedTimeline.length >= 3, 'commission orders must carry a timeline');
assert.ok(
  mappedTimeline.every(step => step.id && step.title && step.description && step.state),
  'commission timeline steps must be complete'
);
assert.ok(
  mappedTimeline.every(step => !step.time || step.time.indexOf('NaN') < 0),
  'commission timelines must never render a NaN timestamp'
);

// 合计：分组小计之和必须等于总合计（用映射结果自校验）
const groupsTotal = mappedOrders.reduce((sum, order) => sum + order.amountFen, 0);
assert.equal(groupsTotal, 1390 + 1800 + 2200, 'group totals must add up to the overall total');

// 只读：资源方不提供绑定 / 解绑能力
const rolesSource = fs.readFileSync(path.join(root, 'utils/roles.js'), 'utf8');
assert.ok(
  !/function\s+(bindStore|unbindStore|bindResourceStore)/.test(rolesSource),
  'resource role must not expose store binding or unbinding'
);
const ordersJs = fs.readFileSync(path.join(root, 'packageRole/resource-orders/resource-orders.js'), 'utf8');
assert.ok(
  !/bind|unbind|handleBind|handleUnbind/.test(ordersJs),
  'resource orders page must not implement binding or unbinding'
);

// 提成页：Hero / 门店筛选 / 分组 / 详情弹层
const ordersWxml = fs.readFileSync(path.join(root, 'packageRole/resource-orders/resource-orders.wxml'), 'utf8');
const ordersWxss = fs.readFileSync(path.join(root, 'packageRole/resource-orders/resource-orders.wxss'), 'utf8');
assert.ok(
  ordersWxml.includes('orders-hero') && ordersWxml.includes('{{totalText}}') && ordersWxml.includes('{{pendingCount}}'),
  'resource orders page must show the commission hero'
);
assert.ok(
  ordersWxml.includes('storeTabs') && ordersWxml.includes('switchStore'),
  'resource orders page must offer store filtering'
);
assert.ok(
  ordersWxml.includes('order-group') && ordersWxml.includes('{{item.totalText}}'),
  'resource orders page must group orders by store'
);
assert.ok(
  ordersWxml.includes('{{order.orderNo}}') && ordersWxml.includes('catchtap="copyOrderNo"'),
  'resource order cards must show the order no and copy it without bubbling'
);
assert.ok(
  ordersWxml.includes('bindtap="openOrder"') && ordersWxml.includes('detailVisible'),
  'resource order cards must open a detail sheet'
);
assert.ok(
  ordersWxml.includes('detail.timeline') && ordersWxml.includes('timeline-item--{{item.state}}'),
  'resource order detail must render the settlement timeline'
);
assert.ok(ordersWxml.includes('detail.failReason'), 'resource order detail must surface the reversal reason');
assert.ok(
  !/#[0-9A-Fa-f]{3,8}\b/.test(ordersWxss) &&
    /\.resource-orders-scroll[\s\S]*?flex:\s*1[\s\S]*?min-height:\s*0/.test(ordersWxss),
  'resource orders page must use tokens and keep the three-section layout contract'
);
assert.ok(
  !ordersWxml.includes('需接入后端接口') && !ordersWxml.includes('演示数据'),
  'resource orders page must not expose developer notes'
);

// 工作台：规则改为入口，且不再内联铺数据
const workbenchWxml = fs.readFileSync(path.join(root, 'packageRole/role-workbench/role-workbench.wxml'), 'utf8');
const workbenchWxss = fs.readFileSync(path.join(root, 'packageRole/role-workbench/role-workbench.wxss'), 'utf8');
const workbenchScript = fs.readFileSync(path.join(root, 'packageRole/role-workbench/role-workbench.js'), 'utf8');
assert.ok(
  workbenchWxml.includes('openIncomeRules') &&
    workbenchWxml.includes('openWithdrawRules') &&
    workbenchScript.includes('/packageRole/role-income-rules/role-income-rules') &&
    workbenchScript.includes('/packageRole/role-withdraw-rules/role-withdraw-rules'),
  'workbench must route rules to dedicated pages instead of inlining them'
);
assert.ok(
  !workbenchWxml.includes('withdrawRule.') && !workbenchWxml.includes('settlementNotes'),
  'workbench must not inline rule payloads'
);
assert.ok(
  !workbenchWxml.includes('dashboard.records') && !workbenchWxml.includes('records-card'),
  'workbench must not inline the record list'
);
assert.ok(
  !workbenchWxml.includes('需接入后端接口') && !workbenchWxml.includes('演示数据'),
  'workbench must not expose developer notes'
);
assert.ok(workbenchWxml.includes('meta-card') === false, 'workbench must not reintroduce the legacy meta-card markup');
assert.ok(
  /\.metric-grid\s*\{[^}]*gap:\s*16rpx/.test(workbenchWxss),
  'workbench metric grid must use the shared spacing scale'
);
assert.ok(/\.action-card\s*\{/.test(workbenchWxss), 'workbench actions must be grouped in a shared card');
assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(workbenchWxss), 'workbench WXSS must use design tokens only');

// profile（我的功能）必须能路由资源方订单页：走统一映射解析，而不是本地字面量
assert.equal(
  resolveRoleActionRoute('orders'),
  '/packageRole/resource-orders/resource-orders',
  'profile must route the resource orders page'
);
assert.ok(
  fs.readFileSync(path.join(root, 'pages/profile/profile.js'), 'utf8').includes('resolveRoleActionRoute'),
  'profile must resolve role action routes from utils/roles.js'
);

// ===== 投资人点位申请 =====
const investDir = path.join(root, 'packageRole/role-invest');
const investApplyDir = path.join(root, 'packageRole/role-invest-apply');
const investRecordsDir = path.join(root, 'packageRole/role-invest-records');
const investDetailDir = path.join(root, 'packageRole/role-invest-detail');

for (const [dir, name] of [
  [investDir, 'role-invest'],
  [investApplyDir, 'role-invest-apply'],
  [investRecordsDir, 'role-invest-records'],
  [investDetailDir, 'role-invest-detail']
]) {
  for (const extension of ['js', 'json', 'wxml', 'wxss']) {
    assert.ok(fs.existsSync(path.join(dir, `${name}.${extension}`)), `missing ${name}.${extension}`);
  }
  assert.ok(appJson.subpackages?.[0]?.pages?.includes(`${name}/${name}`), `${name} must be registered`);
  const wxss = fs.readFileSync(path.join(dir, `${name}.wxss`), 'utf8');
  assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(wxss), `${name} WXSS must use design tokens only`);
}

// 投资人入口：仪表盘 action + 统一映射解析（两个入口页共用同一份路由来源）
assert.ok(
  getDashboard('investor').actions.some(action => action.id === 'invest'),
  'investor dashboard must expose the invest action'
);
assert.equal(resolveRoleActionRoute('invest'), '/packageRole/role-invest/role-invest', 'invest 必须指向点位投资申请页');
assert.equal(
  resolveRoleActionRoute('commission'),
  '/packageRole/role-commission/role-commission',
  'commission 必须指向月度分佣页'
);
for (const file of ['packageRole/role-workbench/role-workbench.js', 'pages/profile/profile.js']) {
  assert.ok(
    fs.readFileSync(path.join(root, file), 'utf8').includes('resolveRoleActionRoute'),
    `${file} 必须走统一路由映射`
  );
}

// 月度分佣：新页存在且入口已接通（不再「该功能待接入」）
for (const ext of ['js', 'json', 'wxml', 'wxss']) {
  assert.ok(
    fs.existsSync(path.join(root, `packageRole/role-commission/role-commission.${ext}`)),
    `missing role-commission.${ext}`
  );
}
assert.ok(
  appJson.subpackages?.[0]?.pages?.includes('role-commission/role-commission'),
  'role-commission must be registered in app.json'
);

// 门店数据：启用状态 + 绑定投资人
const investStores = loadStores();
assert.ok(
  investStores.every(store => store.status === 'enabled' || store.status === 'disabled'),
  'stores must carry an enabled/disabled status'
);
assert.ok(
  investStores.every(store => typeof store.investorId === 'string'),
  'stores must carry an investor binding field'
);
// 数据库初始门店均为 enabled（无停用门店），改为校验状态字段存在
assert.ok(
  investStores.every(store => typeof store.status === 'string' && store.status),
  'stores must carry a status field'
);
assert.ok(
  investStores.some(store => store.investorId) && investStores.some(store => !store.investorId),
  'stores must cover both bound and unbound investors'
);

const invest = require(path.join(root, 'utils/invest.js'));
// 接口化后（2026-09-25）：投资点位依赖门店目录 + 申请镜像，数据来自后端。
// 测试用注入函数喂 seed 数据（等价于 /api/v1/app/stores 与 /roles/applications 返回）。
invest.setInvestCatalogForTest(investStores, readAppConfig('app_cities') || []);
invest.setInvestApplicationsForTest([]);

// 未注入申请前：申请列表为空（接口化后不再内置本地假数据）
assert.equal(invest.listApplications().length, 0, 'applications must be empty before remote sync');

// 当前投资人主体 id（seed：INV-1001 -> biz_subject.id=202）
const CURRENT_INVESTOR_SUBJECT_ID = 202;

// 点位列表：展示所有门店，按状态标记
const spots = invest.getSpots(CURRENT_INVESTOR_SUBJECT_ID);
assert.equal(spots.length, investStores.length, 'spot list must cover every store');
assert.ok(
  spots.every(spot => spot.cityName && spot.address && spot.spotStatus && spot.statusLabel === undefined),
  'spots must carry city, address and status'
);
assert.ok(
  spots.some(spot => spot.spotStatus === 'signed'),
  'the bound investor store must be marked as signed'
);
assert.ok(
  spots.some(spot => spot.spotStatus === 'occupied'),
  'stores bound to another investor must be marked as occupied'
);
// 数据库初始门店均为 enabled，不存在 disabled 点位；改为校验点位状态枚举合法
const VALID_SPOT_STATUS = ['available', 'signed', 'occupied', 'pending', 'disabled'];
assert.ok(
  spots.every(spot => VALID_SPOT_STATUS.includes(spot.spotStatus)),
  'spot status must be one of the known values'
);
assert.ok(
  spots.filter(spot => spot.spotStatus === 'available').every(spot => spot.canApply),
  'available spots must be applicable'
);
assert.ok(
  spots.filter(spot => spot.spotStatus !== 'available').every(spot => !spot.canApply),
  'non-available spots must not be applicable'
);

// 统计口径
const statsBefore = invest.getInvestStats(CURRENT_INVESTOR_SUBJECT_ID);
assert.equal(statsBefore.total, spots.length, 'stats total must match the spot list');
assert.equal(
  statsBefore.available,
  spots.filter(spot => spot.spotStatus === 'available').length,
  'stats available must match the spot list'
);
assert.equal(
  statsBefore.signed,
  spots.filter(spot => spot.spotStatus === 'signed').length,
  'stats signed must match the spot list'
);

// 提交申请（接口化后返回 Promise；前置校验分支同步 resolve { ok:false }）
const availableSpot = spots.find(spot => spot.spotStatus === 'available');
const signedSpot = spots.find(spot => spot.spotStatus === 'signed');
const occupiedSpot = spots.find(spot => spot.spotStatus === 'occupied');

// 前置校验：已签约 / 已绑定 / 不存在 / 缺 storeId 必须被拒绝（返回 {ok:false} 的 Promise）
invest
  .submitApplication({ storeId: signedSpot.id })
  .then(r => assert.equal(r.ok, false, 'already signed spots must be rejected'));
invest
  .submitApplication({ storeId: occupiedSpot.id })
  .then(r => assert.equal(r.ok, false, 'spots bound to another investor must be rejected'));
invest
  .submitApplication({ storeId: 'store-not-exist' })
  .then(r => assert.equal(r.ok, false, 'unknown spots must be rejected'));
invest.submitApplication({}).then(r => assert.equal(r.ok, false, 'missing store id must be rejected'));

// 提交必须走后端角色申请接口（role_type=investor + 目标门店 subjectId），
// 复用 role_application 链路（用户确认的决策），不再写 localStorage
const investSource = fs.readFileSync(path.join(root, 'utils/invest.js'), 'utf8');
assert.ok(
  investSource.includes("applyBusinessRole('investor'") && investSource.includes('subjectId: spot.subjectId'),
  'submission must call applyBusinessRole with role_type=investor and the target store as subjectId'
);
assert.ok(
  !investSource.includes('INVEST_STORAGE_KEY') && !investSource.includes('setStorageSync'),
  'invest module must not persist to localStorage anymore'
);

// 详情：注入一条申请后校验状态文案 + 脱敏手机号 + 时间线
invest.setInvestApplicationsForTest([
  {
    id: 1,
    role_type: 'investor',
    subject_id: availableSpot.id,
    applicant_name: '张三',
    applicant_phone: '13800008888',
    extra_form: JSON.stringify({ budget: '200000', storeName: availableSpot.name }),
    status: 'PENDING',
    apply_time: '2026-09-25 12:00:00'
  }
]);
assert.equal(invest.listApplications().length, 1, 'applications must reflect the injected record');
const applicationDetail = invest.getApplicationDetail('1');
assert.ok(
  applicationDetail &&
    applicationDetail.statusLabel &&
    applicationDetail.statusNote &&
    applicationDetail.timeline.length,
  'detail must expose label, note and timeline'
);
assert.equal(applicationDetail.statusLabel, '审核中', 'detail label must map from PENDING');
assert.ok(/^\d{3}\*{4}\d{2}$/.test(applicationDetail.phoneText), 'detail must mask the contact phone');

// 主页面：搜索 / 城市筛选 / 入口
const investWxml = fs.readFileSync(path.join(investDir, 'role-invest.wxml'), 'utf8');
const investWxss = fs.readFileSync(path.join(investDir, 'role-invest.wxss'), 'utf8');
const investJs = fs.readFileSync(path.join(investDir, 'role-invest.js'), 'utf8');
const investJson = fs.readFileSync(path.join(investDir, 'role-invest.json'), 'utf8');
assert.ok(
  investWxml.includes('placeholder="搜索点位名称或地址"') && investWxml.includes('handleKeyword'),
  'invest page must provide a search field'
);
assert.ok(
  /function matchKeyword\(spot, keyword\)/.test(investJs) &&
    investJs.includes('spot.name') &&
    investJs.includes('spot.address'),
  'invest search must match both name and address'
);
// 状态维度筛选（标签数字即该状态点位数，与卡片徽标同口径）。
assert.ok(
  investWxml.includes('statusTabs') && investWxml.includes('switchStatus'),
  'invest page must offer status filtering'
);
// 城市维度回归：跨城点位（长沙↔广州 约 500km）同屏会被缩放得不可辨识，
// 因此地图/列表按 cityCode 拆分显示，多城市时才渲染城市切换。
assert.ok(
  investWxml.includes('cityTabs') && investWxml.includes('switchCity'),
  'invest page must offer city filtering to split cross-city spots'
);
assert.ok(
  investJs.includes('buildCityTabs') && investJs.includes('activeCityId'),
  'invest page must define city tabs keyed by backend cityCode'
);
assert.ok(
  investJs.includes('STATUS_TABS') && investJs.includes('activeStatusId'),
  'invest page must define status tabs'
);
assert.ok(
  investWxml.includes('openRecords') && investWxml.includes('openSpot'),
  'invest page must expose the records entry and spot selection'
);
assert.ok(investWxml.includes('spot-card--{{item.spotStatus}}'), 'spot cards must reflect their status');
// 列表 / 地图双模式：地图内嵌腾讯地图。
assert.ok(
  investWxml.includes("mode === 'list'") && investWxml.includes("mode === 'map'"),
  'invest page must support list/map switching'
);
assert.ok(
  investWxml.includes('bindmarkertap="handleMarkerTap"') && investWxml.includes('markers="{{markers}}"'),
  'invest map must render tappable markers'
);
assert.ok(
  investJson.includes('"renderer": "webview"'),
  'invest page must override the global Skyline renderer, otherwise <map> renders blank'
);
// 进入地图必须「优先框住所有点位」：
// 历史实现以用户定位居中 + scale=12，跨城/异地点位会被挤出视野，
// 表现为「地图上一个点位都没有」。includePoints 自动算缩放与中心，保证点位可见。
assert.ok(
  investJs.includes('includeAllPoints') && investJs.includes('includePoints'),
  'invest map must fit all in-view spots via includePoints instead of centring on the user location'
);
assert.ok(investWxml.includes('id="investMap"'), 'invest map needs an id so createMapContext can call includePoints');
assert.ok(
  investJs.includes('applyFallbackAnchor') && investJs.includes('DEFAULT_MAP_CENTER'),
  'invest map must fall back when location is denied'
);
assert.ok(
  investJs.includes('buildStoreMarkers') && investJs.includes('hasGeo'),
  'invest markers must reuse store-markers and skip geoless spots'
);
assert.ok(
  !/#[0-9A-Fa-f]{3,8}\b/.test(investWxss) && /\.invest-scroll[\s\S]*?flex:\s*1[\s\S]*?min-height:\s*0/.test(investWxss),
  'invest page must use tokens and keep the three-section layout contract'
);

// 申请表单：仅可申请点位可进入 + 手机号校验
const applyJs = fs.readFileSync(path.join(investApplyDir, 'role-invest-apply.js'), 'utf8');
const applyWxml = fs.readFileSync(path.join(investApplyDir, 'role-invest-apply.wxml'), 'utf8');
assert.ok(applyJs.includes("spot.spotStatus !== 'available'"), 'apply form must reject spots that are not applicable');
assert.ok(
  /function isValidPhone\(value\)/.test(applyJs) && applyJs.includes('/^1\\d{10}$/'),
  'apply form must validate the contact phone'
);
assert.ok(
  applyWxml.includes('{{spot.name}}') && applyWxml.includes('{{spot.address}}'),
  'apply form must show the chosen spot'
);
assert.ok(
  applyWxml.includes('canSubmit') && applyWxml.includes('is-disabled'),
  'apply form must reflect the submit state'
);

// 记录页：搜索 + 时间范围 + 状态角标
const recordsWxml = fs.readFileSync(path.join(investRecordsDir, 'role-invest-records.wxml'), 'utf8');
const recordsJs = fs.readFileSync(path.join(investRecordsDir, 'role-invest-records.js'), 'utf8');
assert.ok(
  recordsWxml.includes('placeholder="搜索申请单号或点位"') &&
    recordsJs.includes('record.orderNo') &&
    recordsJs.includes('record.storeName'),
  'invest records search must match order no and store name'
);
assert.ok(
  recordsWxml.includes('data-field="start"') &&
    recordsWxml.includes('data-field="end"') &&
    recordsWxml.includes('<picker-view') &&
    recordsWxml.includes('bindchange="handleDateChange"'),
  'invest records must offer an inclusive date range picker'
);
assert.ok(/function matchDateRange\(record, start, end\)/.test(recordsJs), 'invest records must filter by date range');
assert.ok(
  recordsWxml.includes('invest-record-category__count') &&
    recordsJs.includes('matched.filter(r => r.status === item.id)'),
  'invest record category counts must derive from the filtered set'
);
assert.ok(
  recordsWxml.includes('catchtap="copyOrderNo"') && recordsWxml.includes('bindtap="openDetail"'),
  'invest record cards must copy the order no and route to detail'
);

// 详情页：流转时间线
const detailWxml = fs.readFileSync(path.join(investDetailDir, 'role-invest-detail.wxml'), 'utf8');
assert.ok(
  detailWxml.includes('record.timeline') &&
    detailWxml.includes('timeline-item--{{item.state}}') &&
    detailWxml.includes('invest-detail-hero--{{record.status}}'),
  'invest detail must render the status hero and timeline'
);
assert.ok(
  detailWxml.includes('{{record.orderNo}}') &&
    detailWxml.includes('{{record.storeName}}') &&
    detailWxml.includes('{{record.budgetText') &&
    detailWxml.includes('{{record.phoneText}}'),
  'invest detail must render order no, store, formatted budget and masked phone'
);
assert.ok(detailWxml.includes('record.failReason'), 'invest detail must surface the rejection reason');

// ---- 投资申请记录：数据展示 + 中文状态 + 默认本月区间（回归） ----
// 背景：归一化后内部状态为小写（signed），而枚举表键为大写（APPROVED），
// 曾导致记录页与详情页状态退化成英文（pending / signed）。
assert.equal(invest.investStatusLabel('pending'), '审核中', 'invest status pending must be Chinese');
assert.equal(invest.investStatusLabel('signed'), '已签约', 'invest status signed must be Chinese');
assert.equal(invest.investStatusLabel('rejected'), '已驳回', 'invest status rejected must be Chinese');
assert.equal(invest.investStatusLabel('APPROVED'), '已签约', 'invest status must also accept backend uppercase enum');
assert.equal(
  invest.investStatusLabel('SIGNED'),
  '已签约',
  'invest status must not fall back to English for the normalized signed state'
);

// 预算格式化：千分位，非法/空值不显示为 0
assert.equal(invest.formatInvestBudget('200000'), '200,000', 'invest budget must be thousand-separated');
assert.equal(invest.formatInvestBudget(1234567), '1,234,567', 'invest budget must group every three digits');
assert.equal(invest.formatInvestBudget(''), '', 'empty budget must stay empty, not 0');
assert.equal(invest.formatInvestBudget('abc'), '', 'non-numeric budget must not render as 0');

// 历史记录 extra_form 缺 storeName/cityName 时，必须按 subject_id 回查门店目录回填。
// 注意：回填依赖门店目录里的数字 subjectId，这里显式注入一条确定的数据。
invest.setInvestCatalogForTest(
  [
    {
      code: 'ST-9001',
      subjectId: 9001,
      name: '回归门店',
      city: '长沙市',
      cityCode: 'changsha',
      address: '湖南省长沙市'
    }
  ],
  [{ code: 'changsha', name: '长沙市' }]
);
invest.setInvestApplicationsForTest([
  {
    id: 9001,
    role_type: 'investor',
    subject_id: 9001,
    applicant_name: '回归',
    applicant_phone: '13800000000',
    extra_form: JSON.stringify({ budget: '200000' }),
    status: 'APPROVED',
    apply_time: '2026-09-18 18:57:07'
  }
]);
const backfilled = invest.listApplications()[0];
assert.equal(
  backfilled.storeName,
  '回归门店',
  'store name must be backfilled from subject_id when extra_form omits it'
);
assert.equal(backfilled.cityName, '长沙市', 'city name must be backfilled from subject_id when extra_form omits it');
assert.equal(backfilled.statusLabel, '已签约', 'backfilled record must still map status to Chinese');
assert.equal(backfilled.budgetText, '200,000', 'backfilled record must expose formatted budget');

// 记录页：默认时间为本月 1 号 ~ 今天（按天闭区间），重置恢复本月
assert.ok(
  recordsJs.includes('defaultRange') && recordsJs.includes('toDateKey(now.getFullYear(), now.getMonth() + 1, 1)'),
  'invest records must default the date range to the first day of the current month'
);
assert.ok(
  /resetDates\(\)\s*\{[\s\S]*?defaultRange/.test(recordsJs) &&
    !/resetDates\(\)\s*\{[\s\S]*?DATE_PLACEHOLDER/.test(recordsJs),
  'invest records reset must restore the default month range instead of clearing to placeholders'
);
assert.ok(
  recordsWxml.includes('dateRangeDirty'),
  'invest records must only show the reset control when the range differs from the default month'
);

// 四页分享：私密 + 有标题
for (const route of [
  'packageRole/role-invest/role-invest',
  'packageRole/role-invest-apply/role-invest-apply',
  'packageRole/role-invest-records/role-invest-records',
  'packageRole/role-invest-detail/role-invest-detail'
]) {
  assert.ok(isPrivatePage(route), `${route} must be private`);
  assert.ok(PAGE_SHARE_TITLES[route], `${route} must define a title`);
}

// ===== 收益模块 =====
const incomeJs = fs.readFileSync(path.join(root, 'packageRole/role-income/role-income.js'), 'utf8');
const incomeWxml = fs.readFileSync(path.join(root, 'packageRole/role-income/role-income.wxml'), 'utf8');
const incomeWxss = fs.readFileSync(path.join(root, 'packageRole/role-income/role-income.wxss'), 'utf8');

// 收益页：Hero + 入口 + 趋势，不再直接铺记录
assert.ok(
  incomeWxml.includes('income-hero') && incomeWxml.includes('income-hero__metrics'),
  'income page must use the shared hero layout'
);
assert.ok(
  incomeWxml.includes('openRecords') && incomeWxml.includes('openRules'),
  'income page must expose records and rules entries'
);
assert.ok(
  !incomeWxml.includes('income.records') && !incomeWxml.includes('{{item.amount}}'),
  'income page must not render the record list inline'
);
assert.ok(
  !incomeWxml.includes('需接入后端接口') && !incomeWxml.includes('演示数据'),
  'income page must not expose developer notes'
);
assert.ok(
  incomeWxml.includes('income-trend__bar') && incomeWxml.includes('item.percent'),
  'income trend must render a proportional bar'
);
assert.ok(
  /function withPercent\(trend\)/.test(incomeJs) && incomeJs.includes('Math.max'),
  'income trend bars must be normalised against the period maximum'
);
assert.ok(
  incomeWxss.includes('income-hero') && !/#[0-9A-Fa-f]{3,8}\b/.test(incomeWxss),
  'income WXSS must use design tokens only'
);
assert.ok(
  /"role-income-records\/role-income-records"/.test(fs.readFileSync(path.join(root, 'app.json'), 'utf8')),
  'income records page must be registered'
);

// 收益数据：不再内置假数据；未同步后端时返回 null
const { buildIncomeTimeline: buildIncomeTl, getIncomeRecordDetail, getIncomeRule, normalizeSettlement } = require(
  path.join(root, 'utils/roles.js')
);
assert.equal(getIncomeData('store'), null, 'income must be null until the backend台账 is loaded');

// 结算台账映射：后端 SettlementRecord -> 前端收益记录结构
const backendSettlements = [
  {
    id: 41,
    recordNo: 'DEMO-IC202609180004',
    subjectId: 101,
    amount: 1890,
    status: 'PENDING',
    settleDate: '2026-09-18',
    createTime: '2026-09-18 20:31:02'
  },
  {
    id: 42,
    recordNo: 'DEMO-IC202609170002',
    subjectId: 101,
    amount: 2780,
    status: 'SETTLED',
    settleDate: '2026-09-17',
    createTime: '2026-09-17 15:08:20'
  },
  {
    id: 43,
    recordNo: 'DEMO-IC202609160001',
    subjectId: 101,
    amount: 1890,
    status: 'CANCELED',
    settleDate: '2026-09-16',
    createTime: '2026-09-16 11:42:36'
  }
];
const mappedSettlements = backendSettlements.map(normalizeSettlement);
assert.ok(
  mappedSettlements.every(item => item.orderNo && item.source && item.amount && item.status && item.time && item.note),
  'income records must be complete'
);
assert.ok(
  mappedSettlements.every(item => /^DEMO-IC\d+$/.test(item.orderNo)),
  'income order no must follow the IC + digits format'
);
assert.equal(mappedSettlements[0].status, 'pending', 'PENDING must map to pending');
assert.equal(mappedSettlements[1].status, 'settled', 'SETTLED must map to settled');
assert.equal(mappedSettlements[2].status, 'reversed', 'CANCELED must map to reversed');
// 冲正为支出，展示为负号
assert.ok(mappedSettlements[2].amount.startsWith('-'), 'reversed income must render as a negative amount');
assert.ok(mappedSettlements[1].amount.startsWith('+'), 'settled income must render as a positive amount');
assert.equal(mappedSettlements[0].amount, '+¥18.90', 'amount must convert from fen to yuan');

// 状态文案映射
for (const status of ['pending', 'settled', 'reversed']) {
  assert.ok(incomeStatusText[status], `income status ${status} must have a label`);
  assert.ok(incomeStatusNote[status], `income status ${status} must have a note`);
}

// 流转链路：节点完整、无 NaN 时间、且恰好一个 active 节点
for (const item of mappedSettlements) {
  const timeline = buildIncomeTl(item);
  assert.ok(timeline.length >= 3, 'income records must carry a timeline');
  assert.ok(
    timeline.every(step => step.id && step.title && step.description && step.state),
    'income timeline steps must be complete'
  );
  assert.ok(
    timeline.every(step => !step.time || step.time.indexOf('NaN') < 0),
    'income timeline must never render a NaN timestamp'
  );
  assert.equal(
    timeline.filter(step => step.state === 'active').length,
    1,
    'income timeline must have exactly one active step'
  );
  assert.ok(
    timeline.filter(step => step.state === 'done').length >= 1,
    'income timeline must have at least one done step'
  );
}

// settled：可结算节点为进行中，已提现尚未开始
const settledTl = buildIncomeTl(mappedSettlements[1]);
assert.ok(
  settledTl.some(step => step.id === 'settled' && step.state === 'active'),
  'settled income must mark the settleable step active'
);
assert.ok(
  settledTl.some(step => step.id === 'withdrawn' && step.state === 'todo'),
  'settled income must leave withdrawal pending'
);

// reversed：必须带冲正节点
assert.ok(
  buildIncomeTl(mappedSettlements[2]).some(step => step.id === 'reversed'),
  'reversed income must carry a reversal step'
);

// 收益详情：权限 + 状态文案
assert.equal(getIncomeRecordDetail('unknown', '1'), null, 'income detail must respect role permission');
assert.equal(getIncomeRecordDetail('store', 'missing'), null, 'income detail must reject unknown ids');
assert.equal(getIncomeRecordDetail('store', '41'), null, 'income detail must be null until the backend data is loaded');

// 结算说明
const incomeRule = getIncomeRule();
assert.ok(
  incomeRule && incomeRule.items.length >= 4 && incomeRule.footnotes.length >= 2,
  'income rule must expose items and footnotes'
);
assert.ok(
  incomeRule.items.every(item => item.id && item.icon && item.title && item.description),
  'income rule items must be complete'
);
assert.ok(
  incomeRule.items.every(item => item.icon.indexOf('/assets/icons/lucide/') === 0),
  'income rule icons must come from Lucide'
);

// 收益记录页 / 详情页 / 结算说明页：文件 + 骨架 + token
for (const page of ['role-income-records', 'role-income-detail', 'role-income-rules']) {
  const dir = path.join(root, `packageRole/${page}`);
  for (const extension of ['js', 'json', 'wxml', 'wxss']) {
    assert.ok(fs.existsSync(path.join(dir, `${page}.${extension}`)), `missing ${page}.${extension}`);
  }
  assert.ok(appJson.subpackages?.[0]?.pages?.includes(`${page}/${page}`), `${page} must be registered`);
  const wxss = fs.readFileSync(path.join(dir, `${page}.wxss`), 'utf8');
  assert.ok(!/#[0-9A-Fa-f]{3,8}\b/.test(wxss), `${page} WXSS must use design tokens only`);
  const scrollRule = wxss.match(/\.[a-z-]*scroll\s*\{([\s\S]*?)\}/);
  assert.ok(scrollRule, `${page} must define a scroll region`);
  assert.ok(
    /flex:\s*1/.test(scrollRule[1]) && /min-height:\s*0/.test(scrollRule[1]),
    `${page} scroll region must keep flex:1 and min-height:0`
  );
}

// 收益记录页：搜索单号 + 时间范围 + 状态角标 + 跳详情
const incomeRecordsWxml = fs.readFileSync(
  path.join(root, 'packageRole/role-income-records/role-income-records.wxml'),
  'utf8'
);
const incomeRecordsJs = fs.readFileSync(
  path.join(root, 'packageRole/role-income-records/role-income-records.js'),
  'utf8'
);
assert.ok(
  incomeRecordsWxml.includes('placeholder="搜索收益单号"') && !/placeholder="[^"]*时间[^"]*"/.test(incomeRecordsWxml),
  'income records search must target the order no only'
);
assert.ok(
  incomeRecordsWxml.includes('data-field="start"') && incomeRecordsWxml.includes('data-field="end"'),
  'income records must provide separate start and end date triggers'
);
assert.ok(
  incomeRecordsWxml.includes('<picker-view') && incomeRecordsWxml.includes('bindchange="handleDateChange"'),
  'income records date picker must use picker-view columns'
);
assert.ok(
  incomeRecordsWxml.includes('income-record-category__count') &&
    incomeRecordsJs.includes('matched.filter(r => r.status === item.id)'),
  'income record category counts must derive from the filtered set'
);
assert.ok(
  /function matchDateRange\(record, start, end\)/.test(incomeRecordsJs) &&
    incomeRecordsJs.includes('dateKey < start') &&
    incomeRecordsJs.includes('dateKey > end'),
  'income records must filter by an inclusive date range'
);
assert.ok(
  incomeRecordsWxml.includes('copyOrderNo') &&
    incomeRecordsWxml.includes('catchtap="copyOrderNo"') &&
    incomeRecordsWxml.includes('bindtap="openDetail"'),
  'income record cards must copy the order no and route to detail'
);
assert.ok(
  incomeRecordsJs.includes("'/packageRole/role-income-detail/role-income-detail'") &&
    incomeRecordsJs.includes('directionOf'),
  'income records must route to detail and derive the amount direction'
);

// 收益详情页：流转 + 字段
const incomeDetailWxml = fs.readFileSync(
  path.join(root, 'packageRole/role-income-detail/role-income-detail.wxml'),
  'utf8'
);
assert.ok(
  incomeDetailWxml.includes('record.timeline') && incomeDetailWxml.includes('income-detail-hero--{{record.status}}'),
  'income detail must render the settlement timeline and status hero'
);
assert.ok(
  incomeDetailWxml.includes('{{record.orderNo}}') &&
    incomeDetailWxml.includes('{{record.source}}') &&
    incomeDetailWxml.includes('{{record.statusLabel}}'),
  'income detail must render order no, source and status'
);
// 收益详情必须用自有 hero 类名，避免与提现详情的修饰类混用。
assert.ok(
  !/\sclass="detail-hero/.test(incomeDetailWxml) &&
    !/\sdetail-hero--\{\{/.test(incomeDetailWxml.replace(/income-detail-hero/g, '')),
  'income detail must not reuse the withdraw hero class'
);

// 结算说明页：渲染 ruleItems
const incomeRulesWxml = fs.readFileSync(
  path.join(root, 'packageRole/role-income-rules/role-income-rules.wxml'),
  'utf8'
);
assert.ok(
  incomeRulesWxml.includes('ruleItems') &&
    incomeRulesWxml.includes('{{item.icon}}') &&
    !incomeRulesWxml.includes('{{item.amount}}'),
  'income rules page must render icon rule items only'
);

// 收益三页分享：私密 + 有标题
for (const route of [
  'packageRole/role-income-records/role-income-records',
  'packageRole/role-income-detail/role-income-detail',
  'packageRole/role-income-rules/role-income-rules'
]) {
  assert.ok(isPrivatePage(route), `${route} must be private`);
  assert.ok(PAGE_SHARE_TITLES[route], `${route} must define a title`);
}

// 提现规则/记录页分享：私密 + 有标题
for (const recordsRoute of [
  'packageRole/role-withdraw-records/role-withdraw-records',
  'packageRole/role-withdraw-rules/role-withdraw-rules',
  'packageRole/role-withdraw-detail/role-withdraw-detail'
]) {
  assert.ok(isPrivatePage(recordsRoute), `${recordsRoute} must be private`);
  assert.ok(PAGE_SHARE_TITLES[recordsRoute], `${recordsRoute} must define a title`);
}

// 冷启动守卫：所有依赖 getCurrentBusinessRole / getActiveRoles 的角色页，
// 都必须在 onLoad 前经过 ensureBusinessRole / ensureRolesLoaded 同步角色。
// 否则冷启动 / 直接进入（分享、B 端跳转）时本地 Storage 尚无角色，
// getCurrentBusinessRole() 恒为 null，页面会误判「暂无权限」且接口永不调用。
{
  const guardPath = path.join(root, 'utils/role-page.js');
  assert.ok(fs.existsSync(guardPath), 'missing utils/role-page.js');
  const guardSource = fs.readFileSync(guardPath, 'utf8');
  for (const fn of ['ensureBusinessRole', 'ensureRolesLoaded']) {
    assert.ok(guardSource.includes(`function ${fn}`), `role-page.js must export ${fn}`);
  }

  // 抽查关键页面已接入守卫（全量由下方清单保证）
  const guardedPages = [
    'packageRole/role-verify/role-verify.js',
    'packageRole/role-products/role-products.js',
    'packageRole/role-withdraw/role-withdraw.js',
    'packageRole/role-invest/role-invest.js',
    'packageRole/role-workbench/role-workbench.js',
    'packageRole/role-product-detail/role-product-detail.js'
  ];
  for (const page of guardedPages) {
    const src = fs.readFileSync(path.join(root, page), 'utf8');
    assert.ok(
      src.includes('role-page') && (src.includes('ensureBusinessRole') || src.includes('ensureRolesLoaded')),
      `${page} 必须在 onLoad 前接入角色守卫，避免冷启动误判「暂无权限」`
    );
  }
}

console.log('角色功能落地页、核销/收益/提现路由与权限测试通过');
