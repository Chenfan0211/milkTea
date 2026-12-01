const { calcMemberPrice } = require('../../utils/member-level');
const { getUserProfile } = require('../../utils/user-profile');
const { resolveAssetUrl } = require('../../utils/asset-url');

/** 商品图加载失败时的本地占位图（运营素材，位于 3x 高清目录）。 */
const FALLBACK_IMAGE = '/assets/images/3x/menu-product.jpg';

Component({
  options: { styleIsolation: 'apply-shared' },
  properties: {
    product: { type: Object, value: {} },
    showDivider: { type: Boolean, value: false }
  },
  data: {
    displayPrice: '',
    imageSrc: FALLBACK_IMAGE
  },
  observers: {
    product(product) {
      if (!product || !product.name) return;
      const listPrice = Number(product.originalPrice || product.price || 0);
      this.setData({
        displayPrice: calcMemberPrice(listPrice, getUserProfile().vipLevel || ''),
        // 兜底再解析一次：即使上游漏了补全，列表也不会出现空白格
        imageSrc: resolveAssetUrl(product.image || '', 'thumb') || FALLBACK_IMAGE
      });
    }
  },
  methods: {
    /**
     * 图片加载失败兜底。
     *
     * 2026-11-27 线上问题：图片地址是不可解析的站内相对路径时，
     * <image> 只会静默空白，没有任何信号。这里补一层显式降级，
     * 让「图挂了」至少表现为可识别的占位图，而不是一片空白。
     */
    handleImageError() {
      if (this.data.imageSrc === FALLBACK_IMAGE) return;
      this.setData({ imageSrc: FALLBACK_IMAGE });
    },
    handleSpec() {
      this.triggerEvent('spec', { product: this.properties.product });
    }
  }
});
