const { buildSpecState } = require('../../utils/spec-sheet');
const { resolveAssetUrl } = require('../../utils/asset-url');

/** 商品图加载失败时的本地占位图（运营素材，位于 3x 高清目录）。 */
const FALLBACK_IMAGE = '/assets/images/3x/menu-product.jpg';

Component({
  properties: {
    visible: { type: Boolean, value: false },
    product: { type: Object, value: {} },
    mode: { type: String, value: 'add' },
    actions: { type: String, value: 'both' },
    initialQuantity: { type: Number, value: 1 },
    initialSelectedOptionIds: { type: Array, value: [] }
  },
  data: {
    state: buildSpecState({}),
    heroImage: FALLBACK_IMAGE
  },
  observers: {
    'visible, product, mode, initialQuantity, initialSelectedOptionIds'(
      visible,
      product,
      mode,
      initialQuantity,
      initialSelectedOptionIds
    ) {
      if (visible) {
        const detail = (product && product.specDetail) || {};
        this.setData({
          state: buildSpecState(product, { mode, initialQuantity, initialSelectedOptionIds }),
          // 兜底再解析一次：即使上游漏了补全，弹层也不会出现空白主图
          heroImage:
            resolveAssetUrl(detail.galleryImage || (product && product.image) || '', 'display') || FALLBACK_IMAGE
        });
      }
    }
  },
  methods: {
    noop() {},
    /**
     * 主图加载失败兜底。
     *
     * 2026-11-27 线上问题：图片地址不可解析时 <image> 只会静默空白。
     * 这里显式降级为占位图，让故障可见、可感知，而不是一片白。
     */
    handleHeroImageError() {
      if (this.data.heroImage === FALLBACK_IMAGE) return;
      this.setData({ heroImage: FALLBACK_IMAGE });
    },
    handleClose() {
      this.triggerEvent('close');
    },
    handleShare() {
      wx.showToast({ title: '分享暂未接入', icon: 'none' });
    },
    handleScroll() {
      if (this.data.state.showTasteTip) {
        this.setData({ 'state.showTasteTip': false });
      }
    },
    toggleExpand() {
      this.setData({ 'state.expanded': !this.data.state.expanded });
    },
    selectOption(event) {
      const { groupId, optionId } = event.currentTarget.dataset;
      const specGroups = this.data.state.specGroups.map(group => {
        if (group.id !== groupId) return group;
        return {
          ...group,
          options: group.options.map(option => ({
            ...option,
            selected: option.id === optionId
          }))
        };
      });
      const nextState = buildSpecState(
        {
          ...this.properties.product,
          specDetail: {
            ...this.properties.product.specDetail,
            specGroups
          }
        },
        {
          mode: this.properties.mode,
          initialQuantity: this.data.state.quantity
        }
      );
      this.setData({
        state: {
          ...nextState,
          expanded: this.data.state.expanded,
          quantity: this.data.state.quantity,
          favorite: this.data.state.favorite,
          showTasteTip: false
        }
      });
    },
    increaseQuantity() {
      this.setData({ 'state.quantity': this.data.state.quantity + 1 });
    },
    decreaseQuantity() {
      if (this.data.state.quantity <= 1) return;
      this.setData({ 'state.quantity': this.data.state.quantity - 1 });
    },
    toggleFavorite() {
      const favorite = !this.data.state.favorite;
      this.setData({ 'state.favorite': favorite });
      this.triggerEvent('favorite', { favorite });
    },
    handleBuy() {
      this.triggerEvent('buy', this.buildOrderPayload());
    },
    handleAddCart() {
      this.triggerEvent('addcart', this.buildOrderPayload());
    },
    handleUpdateCart() {
      this.triggerEvent('updatecart', this.buildOrderPayload());
    },
    buildOrderPayload() {
      return {
        product: this.properties.product,
        selectedOptions: this.data.state.selectedOptions,
        quantity: this.data.state.quantity,
        unitPrice: this.data.state.memberPrice,
        storedValuePrice: this.data.state.storedValuePrice,
        storedValueDiscount: this.data.state.storedValueDiscount,
        originalPrice: this.data.state.originalPrice,
        specText: this.data.state.specText
      };
    }
  }
});
