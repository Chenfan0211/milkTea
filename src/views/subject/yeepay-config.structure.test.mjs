import test from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const testDir = dirname(fileURLToPath(import.meta.url));
const projectRoot = resolve(testDir, '../../..');

function read(relativePath) {
  const absolutePath = resolve(projectRoot, relativePath);
  assert.equal(existsSync(absolutePath), true, `missing ${relativePath}`);
  return readFileSync(absolutePath, 'utf8');
}

/**
 * 易宝支付配置页面结构测试。
 *
 * <p>锁住几个「改错了不会报错、只会在真实支付/分账时才炸」的关键点：
 * 1) 私钥永不回显，输入框必须从空开始且留空 = 不修改；
 * 2) 提交必须分三个去向（biz_subject / 微信配置 / 易宝配置），
 *    混给通用 CRUD 会被字段白名单静默丢弃；
 * 3) 保存后必须提示重启 trade-service（配置不热加载）。
 */
test('yeepay config editor exists and is wired into platform page', () => {
  const page = read('src/views/subject/platform/index.vue');
  const editor = read('src/views/subject/platform/YeepayConfigEditor.vue');

  assert.match(page, /YeepayConfigEditor/, '平台主体页必须引入易宝配置弹窗');
  assert.match(page, /<YeepayConfigEditor/, '模板中必须挂载易宝配置弹窗');
  assert.match(page, /易宝支付配置/, '工具栏必须有「易宝支付配置」入口');
  assert.match(editor, /name:\s*'YeepayConfigEditor'/, '组件必须声明 name');
});

test('yeepay config editor reads and writes via dedicated API', () => {
  const editor = read('src/views/subject/platform/YeepayConfigEditor.vue');
  const api = read('src/service/api/crud.ts');

  assert.match(api, /export async function fetchYeepayConfig/, '必须封装 fetchYeepayConfig');
  assert.match(api, /export async function saveYeepayConfig/, '必须封装 saveYeepayConfig');
  assert.match(api, /\/api\/v1\/admin\/platform\/yeepay/, '必须调用专用易宝配置接口');

  assert.match(editor, /fetchYeepayConfig/, '弹窗必须读取现有配置');
  assert.match(editor, /saveYeepayConfig/, '弹窗必须保存配置');
  // 易宝配置不能走通用 CRUD：那些字段不在 biz_subject 白名单里，会被静默丢弃
  assert.doesNotMatch(
    editor,
    /store\.(update|add)\('subjects'/,
    '易宝字段绝不能走通用 subjects CRUD（会被白名单丢弃）'
  );
});

test('private key is never echoed back and empty means unchanged', () => {
  const editor = read('src/views/subject/platform/YeepayConfigEditor.vue');
  const api = read('src/service/api/crud.ts');

  // 后端只给布尔值，前端不能尝试回填私钥内容
  assert.match(api, /privateKeyConfigured\?: boolean/, 'API 类型必须只有 privateKeyConfigured 布尔值');
  assert.doesNotMatch(api, /privateKey\??:\s*string\s*\|\s*null/, 'API 响应类型不得包含私钥字段');

  // 私钥输入框必须是密码类型 + 从空开始
  assert.match(editor, /type="password"|type:\s*'password'/, '私钥输入必须是密码框');
  assert.match(editor, /privateKeyInput\.value = ''/, '私钥输入框必须重置为空（不回显）');

  // 留空 = 不修改：只在真的输入时才把 privateKey 放进 payload
  assert.match(
    editor,
    /if\s*\(\s*plainPrivateKey\s*\)\s*payload\.privateKey\s*=/,
    '私钥留空时不得把 privateKey 放进请求体（后端据此判断是否修改）'
  );
});

test('save flow tells the operator to restart trade-service', () => {
  const editor = read('src/views/subject/platform/YeepayConfigEditor.vue');

  assert.match(editor, /重启 trade-service/, '必须提示重启 trade-service');
  assert.match(editor, /需重启生效|重启.*生效/, '必须明确「保存 ≠ 生效」');
});
