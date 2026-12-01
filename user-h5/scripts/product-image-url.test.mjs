/**
 * 商品图片地址回归测试。
 *
 * 背景（2026-11-27 线上问题）：
 * 后台上传的商品图存成 /api/v1/files/public/xxx.jpg 这种站内相对路径，
 * 而小程序 <image> 会把 "/" 开头的地址当**代码包内路径**解析，
 * 代码包里没有该文件 -> 静默空白（连裂图图标都不出现）。
 *
 * 表现特征：种子数据（/assets/images/3x/...）正常，后台上传的商品全是空白，
 * 于是线上呈现为「部分商品看不到图」。图片资源本身与 CDN、权限均无关。
 *
 * 本测试锁住三件事：
 *   1. /api/ 相对路径必须补全为 BASE_URL 绝对地址；
 *   2. /assets/ 本地资源必须保持相对路径（补全反而会 404）；
 *   3. 所有图片入口（菜单镜像、规格归一化、购物车、订单、推荐加购）都走同一套解析。
 */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const config = require(path.join(root, 'config.js'));
const { resolveAssetUrl } = require(path.join(root, 'utils/asset-url.js'));

const BASE = String(config.BASE_URL || '').replace(/\/+$/, '');
const PUBLIC_IMAGE = '/api/v1/files/public/b149cc0c76294bb29ad9bf0b0e5d1975.jpg';
const LOCAL_IMAGE = '/assets/images/3x/menu-product.jpg';

// ----------------------------------------------------------------
// 一、地址解析：/api/ 补全，/assets/ 保持原样
// ----------------------------------------------------------------
assert.ok(BASE.startsWith('https://'), 'BASE_URL 必须是 HTTPS 域名，真机才能加载图片');

assert.equal(
  resolveAssetUrl(PUBLIC_IMAGE),
  `${BASE}${PUBLIC_IMAGE}`,
  '/api/ 相对路径必须补全为 BASE_URL 绝对地址，否则 <image> 会当代码包内路径而静默空白'
);
assert.equal(
  resolveAssetUrl(PUBLIC_IMAGE, 'thumb'),
  `${BASE}${PUBLIC_IMAGE}?variant=thumb`,
  '列表小图必须追加 thumb 规格，降低流量'
);
assert.equal(
  resolveAssetUrl(PUBLIC_IMAGE, 'display'),
  `${BASE}${PUBLIC_IMAGE}?variant=display`,
  '详情大图必须追加 display 规格'
);
assert.equal(
  resolveAssetUrl(`${PUBLIC_IMAGE}?variant=thumb`, 'display'),
  `${BASE}${PUBLIC_IMAGE}?variant=thumb`,
  '已带 variant 的地址不得被重复追加'
);

assert.equal(resolveAssetUrl(LOCAL_IMAGE), LOCAL_IMAGE, '/assets 本地资源必须保持相对路径');
assert.equal(
  resolveAssetUrl(LOCAL_IMAGE, 'thumb'),
  LOCAL_IMAGE,
  '/assets 本地资源不得追加 variant（本地文件无该处理链路）'
);

const absolute = 'https://cdn.example.com/product.jpg';
assert.equal(resolveAssetUrl(absolute), absolute, '完整 http(s) 地址必须原样返回');
assert.equal(resolveAssetUrl(''), '', '空值必须返回空串，交由调用方兜底');
assert.equal(resolveAssetUrl(null), '', 'null 必须返回空串');
assert.equal(resolveAssetUrl(undefined), '', 'undefined 必须返回空串');
assert.equal(resolveAssetUrl('wxfile://tmp_abc.jpg'), 'wxfile://tmp_abc.jpg', '本地临时文件路径必须原样返回');

// ----------------------------------------------------------------
// 二、规格归一化：列表图与弹层主图同源
// ----------------------------------------------------------------
const { normalizeSpecProduct } = require(path.join(root, 'utils/spec-sheet.js'));

const normalized = normalizeSpecProduct({
  id: '1001',
  name: '黑糖姜汁拿铁咖啡',
  price: 1600,
  originalPrice: 1600,
  image: PUBLIC_IMAGE,
  galleryImage: PUBLIC_IMAGE,
  description: '浓缩咖啡 + 黑糖姜汁 + 鲜牛乳'
});

assert.equal(
  normalized.image,
  `${BASE}${PUBLIC_IMAGE}?variant=thumb`,
  '列表卡读取的顶层 image 必须补全为绝对地址（+thumb）'
);
assert.equal(
  normalized.specDetail.galleryImage,
  `${BASE}${PUBLIC_IMAGE}?variant=display`,
  '规格弹层读取的 specDetail.galleryImage 必须补全为绝对地址（+display）'
);
assert.equal(normalized.price, 16, '金额换算不受图片修复影响（分 -> 元必须保持）');

// 幂等：重复归一化不得把地址越拼越长
const twice = normalizeSpecProduct(normalized);
assert.equal(twice.image, normalized.image, '重复归一化必须幂等（image）');
assert.equal(twice.specDetail.galleryImage, normalized.specDetail.galleryImage, '重复归一化必须幂等（galleryImage）');

// 已带 specDetail 的对象（订单快照 / 旧缓存）也要补齐图片地址
const alreadyNormalized = normalizeSpecProduct({
  id: '1002',
  name: '蜜瓜茉莉咖啡',
  image: PUBLIC_IMAGE,
  specDetail: { galleryImage: PUBLIC_IMAGE, specGroups: [], tips: [] }
});
assert.equal(alreadyNormalized.image, `${BASE}${PUBLIC_IMAGE}?variant=thumb`, '已带 specDetail 的对象不得跳过图片补全');
assert.equal(
  alreadyNormalized.specDetail.galleryImage,
  `${BASE}${PUBLIC_IMAGE}?variant=display`,
  '已带 specDetail 的对象主图也必须补全'
);

// 本地资源不受影响
const localProduct = normalizeSpecProduct({ id: 'classic-001', name: '五窨茉莉抹茶', image: LOCAL_IMAGE });
assert.equal(localProduct.image, LOCAL_IMAGE, '本地图片不得被改成绝对地址');
assert.equal(localProduct.specDetail.galleryImage, LOCAL_IMAGE, '本地主图不得被改成绝对地址');

// ----------------------------------------------------------------
// 三、菜单镜像：所有读镜像的页面都能拿到可用地址
// ----------------------------------------------------------------
const listing = require(path.join(root, 'utils/product-listing.js'));

listing.setMenuCatalogForTest([
  {
    id: 'menu',
    label: '菜单',
    groups: [
      {
        id: 'all',
        label: '全部',
        categories: [
          {
            id: 'astaxanthin',
            label: '虾青素系列',
            products: [
              { id: '1001', name: '黑糖姜汁拿铁咖啡', price: 1600, image: PUBLIC_IMAGE, galleryImage: PUBLIC_IMAGE }
            ]
          }
        ]
      }
    ]
  }
]);

const mirrored = listing.getMenuCatalog()[0].groups[0].categories[0].products[0];
assert.equal(
  mirrored.image,
  `${BASE}${PUBLIC_IMAGE}?variant=thumb`,
  '菜单镜像必须补全商品图，否则优惠券/推荐/报告页复用镜像时同样空白'
);
assert.equal(mirrored.galleryImage, `${BASE}${PUBLIC_IMAGE}?variant=display`, '菜单镜像必须补全详情主图');

const flattened = listing.getAllProducts()[0];
assert.equal(flattened.image, `${BASE}${PUBLIC_IMAGE}?variant=thumb`, 'flattenProducts 输出必须带补全后的图片地址');

// ----------------------------------------------------------------
// 四、购物车与订单链路
// ----------------------------------------------------------------
const { buildCartItem } = require(path.join(root, 'utils/cart.js'));

const cartItem = buildCartItem({
  product: { id: '1001', name: '黑糖姜汁拿铁咖啡', image: PUBLIC_IMAGE },
  selectedOptions: [],
  quantity: 1,
  unitPrice: 12.8,
  originalPrice: 16
});
assert.equal(
  cartItem.image,
  `${BASE}${PUBLIC_IMAGE}?variant=thumb`,
  '购物车条目图必须补全，否则购物车与结算页缩略图空白'
);

const orders = require(path.join(root, 'utils/orders.js'));
const decoratedOrder = orders.decorateOrder(
  orders.normalizeOrderShape({
    id: 'o-1',
    orderNo: 'NO-1',
    category: 'store',
    orderStatus: 'paid',
    items: [{ productId: '1001', name: '黑糖姜汁拿铁咖啡', image: PUBLIC_IMAGE, quantity: 1, unitPrice: 1280 }]
  }),
  Date.parse('2026-11-27 10:00:00')
);
assert.equal(
  decoratedOrder.items[0].image,
  `${BASE}${PUBLIC_IMAGE}?variant=thumb`,
  '订单条目图必须补全（后端下发的是商品图快照）'
);
assert.equal(
  decoratedOrder.coverImage,
  `${BASE}${PUBLIC_IMAGE}?variant=thumb`,
  '订单封面图必须补全为绝对地址（无显式封面时继承首个条目图的 thumb 规格）'
);

// 条目图缺失时仍保留本地兜底，不得变成空串
const fallbackOrder = orders.decorateOrder(
  orders.normalizeOrderShape({
    id: 'o-2',
    orderNo: 'NO-2',
    category: 'store',
    orderStatus: 'paid',
    items: [{ productId: 'x', name: '无图商品', quantity: 1, unitPrice: 100 }]
  }),
  Date.parse('2026-11-27 10:00:00')
);
assert.equal(fallbackOrder.items[0].image, LOCAL_IMAGE, '条目无图时必须回落本地占位图，保持既有兜底口径');

// ----------------------------------------------------------------
// 五、推荐加购链路
// ----------------------------------------------------------------
const recommendation = require(path.join(root, 'utils/recommendation-cart.js'));
const requestItems = recommendation.normalizeRequestItems([
  { productId: '1001', name: '黑糖姜汁拿铁咖啡', image: PUBLIC_IMAGE }
]);
assert.equal(requestItems[0].image, `${BASE}${PUBLIC_IMAGE}?variant=thumb`, '推荐加购条目图必须补全');

// ----------------------------------------------------------------
// 六、渲染层兜底：加载失败必须显式降级，而不是静默空白
// ----------------------------------------------------------------
const productCardWxml = fs.readFileSync(path.join(root, 'components/product-card/product-card.wxml'), 'utf8');
const productCardJs = fs.readFileSync(path.join(root, 'components/product-card/product-card.js'), 'utf8');
assert.ok(
  productCardWxml.includes('binderror="handleImageError"'),
  '商品卡主图必须绑定 binderror，否则图片挂掉时用户只看到一片空白'
);
assert.ok(
  productCardJs.includes('FALLBACK_IMAGE') && productCardJs.includes('menu-product.jpg'),
  '商品卡必须内置本地占位图兜底'
);

const specSheetWxml = fs.readFileSync(path.join(root, 'components/spec-sheet/spec-sheet.wxml'), 'utf8');
const specSheetJs = fs.readFileSync(path.join(root, 'components/spec-sheet/spec-sheet.js'), 'utf8');
assert.ok(specSheetWxml.includes('binderror="handleHeroImageError"'), '规格弹层主图必须绑定 binderror');
assert.ok(
  specSheetJs.includes('FALLBACK_IMAGE') && specSheetJs.includes('menu-product.jpg'),
  '规格弹层必须内置本地占位图兜底'
);

console.log('product-image-url.test.mjs: passed');
