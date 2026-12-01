const { calcMemberPrice } = require('./member-level');
const { getUserProfile } = require('./user-profile');
const { resolveAssetUrl } = require('./asset-url');

function roundMoney(value, digits = 2) {
  const factor = Math.pow(10, digits);
  return Math.round(value * factor) / factor;
}

function cloneSpecGroups(groups = []) {
  return groups.map(group => ({
    ...group,
    options: group.options.map(option => ({ ...option }))
  }));
}

/**
 * 后端金额单位为「分」，前端按「元」展示。
 * 兼容两种来源：后端 /api/v1/app/menu（分为单位）与已换算过的元数据。
 */
function fromCents(value) {
  const num = Number(value);
  if (!Number.isFinite(num)) return 0;
  return roundMoney(num / 100);
}

/**
 * 补全商品对象的图片地址（幂等）。
 *
 * 后端后台上传的图存的是 /api/v1/files/public/... 站内相对路径，
 * 小程序 <image> 会把它当代码包内路径解析，找不到文件便静默空白
 * （2026-11-27 线上「部分商品看不到图」的根因）。
 * 顶层 image 与 specDetail.galleryImage 必须同源处理，
 * 否则会出现「弹层有图、列表空白」这类割裂。
 */
function withResolvedImages(product) {
  const source = product || {};
  const detail = source.specDetail;
  const next = Object.assign({}, source, {
    image: resolveAssetUrl(source.image || source.galleryImage || '', 'thumb'),
    badgeIcon: resolveAssetUrl(source.badgeIcon || '')
  });
  if (detail) {
    next.specDetail = Object.assign({}, detail, {
      galleryImage: resolveAssetUrl(detail.galleryImage || source.image || '', 'display')
    });
  }
  return next;
}

/**
 * 把后端 /api/v1/app/menu 下发的扁平商品字段适配为 spec-sheet 需要的 specDetail 结构。
 *
 * 后端 MenuDTO.MenuProduct 使用扁平字段（ingredients / specGroups / specTag），
 * 而规格弹层 WXML 读取的是两层结构 product.specDetail.*，层级不一致会导致弹层空白，
 * 因此这里做一次幂等的归一化。
 */
function normalizeSpecProduct(product = {}) {
  const source = product || {};
  if (!source.id) return source;
  // 已归一化过的对象仍要补图片地址：它可能来自订单快照或旧缓存，
  // 带着后端下发的 /api/... 相对路径而不再经过下面的字段适配。
  if (source.specDetail) return withResolvedImages(source);

  const price = source.price == null ? 0 : fromCents(source.price);
  const originalPrice = source.originalPrice == null ? price : fromCents(source.originalPrice);
  const storedValuePrice = source.storedValuePrice == null ? 0 : fromCents(source.storedValuePrice);

  const specDetail = {
    // 后端后台上传的图存的是 /api/v1/files/public/... 站内相对路径，
    // 小程序 <image> 会把它当代码包内路径解析导致静默空白（2026-11-27 线上问题）。
    // 统一在这里补全为绝对地址，覆盖列表卡、规格弹层与详情页三处渲染。
    galleryImage: resolveAssetUrl(source.galleryImage || source.image || '', 'display'),
    imageDisclaimer: source.imageDisclaimer || '',
    promotionText: source.promotionText || '',
    priceLabel: source.priceLabel || '会员价',
    startPrice: price,
    originalBasePrice: originalPrice,
    storedValuePrice,
    tag: source.specTag || '',
    description: source.description || '',
    ingredients: source.ingredients || '',
    allergens: source.allergens || '',
    cupCapacity: source.cupCapacity || '',
    tips: Array.isArray(source.tips) ? source.tips.slice() : [],
    specGroups: (source.specGroups || []).map(group => ({
      id: group.id,
      label: group.label,
      options: (group.options || []).map(option => ({
        id: option.id,
        label: option.label,
        priceDelta: option.priceDelta ? fromCents(option.priceDelta) : 0,
        selected: Boolean(option.selected),
        icon: option.icon
      }))
    }))
  };

  return withResolvedImages(
    Object.assign({}, source, {
      price,
      originalPrice,
      storedValuePrice,
      specDetail
    })
  );
}

function buildSpecState(product = {}, options = {}) {
  const detail = product.specDetail || {};
  const specGroups = cloneSpecGroups(detail.specGroups);
  const selectedIds = options.initialSelectedOptionIds || [];
  const selectedOptions = [];
  const selectedLabels = [];

  for (const group of specGroups) {
    const selected =
      group.options.find(option => selectedIds.includes(option.id)) ||
      group.options.find(option => option.selected) ||
      group.options[0];

    group.options = group.options.map(option =>
      Object.assign({}, option, {
        selected: Boolean(selected && selected.id === option.id)
      })
    );

    if (selected) {
      selectedOptions.push({ groupId: group.id, ...selected });
      selectedLabels.push(selected.label);
    }
  }

  const addOnTotal = selectedOptions.reduce((sum, option) => sum + (option.priceDelta || 0), 0);
  const priceMode = options.priceMode === 'sale' ? 'sale' : '';
  const saleBasePrice = Number(detail.startPrice || product.price || 0);
  const listPrice = Number(detail.originalBasePrice || product.originalPrice || saleBasePrice);
  let memberBasePrice = saleBasePrice;
  if (priceMode !== 'sale') {
    const vipLevel = getUserProfile().vipLevel || '';
    memberBasePrice = calcMemberPrice(listPrice, vipLevel);
  }
  const memberPrice = roundMoney(memberBasePrice + addOnTotal);
  const originalPrice = roundMoney(listPrice + addOnTotal);
  const storedValueDiscount = roundMoney(detail.storedValuePrice || product.storedValuePrice || 0);
  const storedValuePrice = roundMoney(memberPrice - storedValueDiscount);
  const specText = selectedLabels.join(',');

  return {
    expanded: false,
    priceMode,
    quantity: Math.max(1, Number(options.initialQuantity) || 1),
    favorite: false,
    showTasteTip: options.mode !== 'edit',
    specGroups,
    selectedOptions,
    memberPrice,
    originalPrice,
    storedValuePrice,
    storedValueDiscount,
    specText
  };
}

module.exports = {
  buildSpecState,
  normalizeSpecProduct,
  roundMoney
};
