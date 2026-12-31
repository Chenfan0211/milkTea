const { withShare } = require('../../utils/share');
const navigate = require('../../utils/navigate');
const featurePolicy = require('../../utils/feature-policy');
const tabBarConfig = require('../../utils/tab-bar-config');
const profileBanner = require('../../utils/profile-banner');
const bannerTarget = require('../../utils/banner-target');
const {
  DEFAULT_AVATAR,
  getUserProfile,
  maskPhone,
  roundMoney,
  saveUserProfile,
  refreshUserProfileFromRemote
} = require('../../utils/user-profile');
const { getPoints, notifyPointsChanged } = require('../../utils/points');
const { buildLevelMeta, refreshMemberLevelsFromRemote } = require('../../utils/member-level');
const {
  getActiveRoles,
  getCurrentBusinessRole,
  getPendingRoles,
  getDashboard,
  resolveRoleActionRoute,
  switchRole,
  switchToConsumer,
  syncRolesFromRemote
} = require('../../utils/roles');
const loginGuard = require('../../utils/login-guard');
const auth = require('../../utils/auth');
const authState = require('../../utils/auth-state');
const api = require('../../utils/api');
const promotionShare = require('../../utils/promotion-share');
const { loadPromotionQr, previewPromotionQr } = require('../../utils/promotion-qr');
const { getUsableCouponCount, refreshCouponsFromRemote } = require('../../utils/coupons');
const { pickGiftCardRecords, resolveGiftCardDisplay } = require('../../utils/gift-card');

const initialProfile = getUserProfile();
const initialMeta = buildLevelMeta(initialProfile);

/**
 * 金额展示：储值余额固定 2 位小数（940.2 -> "940.20"）。
 * value 保持 number 类型（便于断言与计算），display 专供渲染。
 */
function formatBalance(value) {
  return roundMoney(Number(value) || 0).toFixed(2);
}

/**
 * 「我的功能」暂缓上线的入口（前端隐藏名单）。
 *
 * 活动报名功能尚未开发完成；
 * 后端 profile_functions 配置仍保留这些项，便于后台继续维护图标与文案。
 * 后续功能开发完成后，把对应 id 从本数组移除即可恢复展示。
 */
const HIDDEN_PROFILE_FUNCTIONS = ['activity'];

function filterProfileFunctions(functions) {
  const list = Array.isArray(functions) ? functions : [];
  return list.filter(
    item => item && typeof item.id === 'string' && item.id.trim() && !HIDDEN_PROFILE_FUNCTIONS.includes(item.id)
  );
}

function buildRoleFunctions(roleId) {
  if (!roleId) return [];
  const dashboard = getDashboard(roleId);
  if (!dashboard || !Array.isArray(dashboard.actions)) return [];
  return dashboard.actions.map(item => ({
    id: `role-${item.id}`,
    label: item.label,
    icon: item.icon,
    actionId: item.id,
    roleOnly: true
  }));
}

Page(
  withShare({
    data: {
      profileFunctions: filterProfileFunctions([]),
      profileBanners: profileBanner.DEFAULT_PROFILE_BANNERS.map(item => Object.assign({}, item)),
      roleFunctions: [],
      userProfile: initialProfile,
      businessRole: null,
      pendingRoleCount: 0,
      stats: [
        // 优惠券张数只能从券包缓存派生：资料缓存（/auth/me）不含券数量
        { id: 'coupon', label: '优惠券', value: getUsableCouponCount() },
        {
          id: 'balance',
          label: '储值余额',
          value: initialProfile.balance,
          display: formatBalance(initialProfile.balance)
        },
        { id: 'points', label: '时光值', value: initialProfile.points },
        { id: 'gift', label: '礼品卡', value: 0 }
      ],
      progressPercent: 0,
      loggedIn: false,
      phoneMasked: '',
      remoteUser: null,
      promotionProfile: null,
      promotionQr: '',
      promotionQrError: '',
      promotionQrLoading: false,
      vipLevel: initialMeta.currentName,
      nextLevel: initialMeta.nextName,
      progressCurrent: initialMeta.currentGrowth,
      progressTarget: initialMeta.progressTarget,
      // 未授权头像时的默认头像（避免空白）
      defaultAvatar: DEFAULT_AVATAR,
      // 礼品卡列表是否已加载（区分「加载中」与「确实无卡」，避免空态闪切）
      giftCardsLoaded: false
    },
    onLoad() {
      this.syncLevel();
      // 会员等级来自接口：拉取后重建等级卡（否则等级名与进度条为空）
      refreshMemberLevelsFromRemote().then(() => this.syncLevel());
      // 订阅时光值广播：其它页签到 / 兑换 / 远端刷新后，本页卡片立即同步
      const app = getApp();
      if (app && typeof app.subscribePoints === 'function') {
        this.unsubscribePoints = app.subscribePoints(points => {
          const app2 = getApp();
          if (app2 && app2.globalData) app2.globalData.points = points;
          const stats = this.data.stats.map(item =>
            item.id === 'points' ? Object.assign({}, item, { value: points }) : item
          );
          this.setData({ stats });
        });
      }
    },
    onUnload() {
      if (typeof this.unsubscribePoints === 'function') this.unsubscribePoints();
      this.promotionRequestId = (this.promotionRequestId || 0) + 1;
    },
    /**
     * 重算资产统计卡（时光值 / 储值余额 / 优惠券 / 礼品卡）。
     *
     * 为什么抽成方法：onShow 先渲染本地缓存，远端 fetchMe 返回后还要再刷一次。
     * 原先这两处各写一份 stats 组装逻辑，远端回来时漏了刷新，
     * 导致「我的」页时光值长期停留在旧值（与时光值商城不一致）。
     *
     * 优惠券张数的口径：只认券包缓存（utils/coupons）里的可用券，
     * 与首页「优惠券N张」、券包「未使用」Tab 完全一致。
     * 历史上这里读的是资料缓存里的 userProfile.couponCount，而该字段被写死为 0，
     * 于是 fetchMe 的这次重算会把券包接口刚取到的张数覆盖成 0 ——
     * 表现为「进页面是 1，从储值余额页返回后变 0」（两条请求谁后返回谁赢）。
     * 张数改为从券包缓存派生后，两条链路读的是同一份数据，竞争自然消失。
     *
     * 同时把最新时光值写回 globalData 会话镜像，保证其他页面读到同一份数据。
     */
    refreshAssetStats() {
      const userProfile = getUserProfile();
      const points = Number(userProfile.points) || 0;
      const app = getApp();
      if (app && app.globalData) app.globalData.points = points;
      const stats = this.data.stats.map(item => {
        if (item.id === 'points') return Object.assign({}, item, { value: points });
        if (item.id === 'balance')
          return Object.assign({}, item, { value: userProfile.balance, display: formatBalance(userProfile.balance) });
        if (item.id === 'coupon') return Object.assign({}, item, { value: getUsableCouponCount() });

        return item;
      });
      this.setData({
        stats,
        userProfile
      });
    },
    /**
     * 应用「我的礼品卡」远端数据：
     *   - 数字卡「礼品卡」只统计待核销卡（status === ACTIVE），口径与「我的礼品卡」页一致；
     *   - 底部列表展示前 2 张；
     *   - 无论有无卡都标记已加载，避免「暂无」与「有卡」之间闪切。
     */
    applyGiftCards(cards) {
      const cardList = pickGiftCardRecords(cards);
      const decorated = cardList.map(card => {
        const display = resolveGiftCardDisplay(card);
        return Object.assign({}, card, {
          name: display.name,
          image: display.image,
          pendingVerify: card.status === 'ACTIVE'
        });
      });
      const pendingCount = decorated.filter(card => card.pendingVerify).length;
      const stats = this.data.stats.map(item => {
        if (item.id === 'gift') return Object.assign({}, item, { value: pendingCount });
        return item;
      });
      this.setData({ giftCards: decorated.slice(0, 2), stats, giftCardsLoaded: true });
    },

    onShow() {
      const app = getApp();
      const userProfile = getUserProfile();
      const businessRole = getCurrentBusinessRole();
      const pendingRoles = getPendingRoles();
      // 先用本地缓存渲染（秒出），随后远端返回时会再次刷新资产卡
      this.refreshAssetStats();
      this.setData({
        businessRole,
        pendingRoleCount: pendingRoles.length,
        roleFunctions: buildRoleFunctions(businessRole && businessRole.id)
      });
      // 经营角色以后端 /roles/mine 为准：同步后刷新身份徽章与门店功能入口。
      // 用户已绑定门店时，此前因「我的」页从不同步角色，徽章/功能始终为空。
      syncRolesFromRemote()
        .then(() => {
          const nextRole = getCurrentBusinessRole();
          const nextPending = getPendingRoles();
          this.setData({
            businessRole: nextRole,
            pendingRoleCount: nextPending.length,
            roleFunctions: buildRoleFunctions(nextRole && nextRole.id)
          });
        })
        .catch(error => {
          // 经营角色接口失败此前完全静默，表现为「已开通门店经营者却怎么都不显示徽章」，
          // 排查时无从下手。这里保留上次缓存渲染，同时把失败原因打到 Console（不弹窗打扰用户）。
          console.warn('[profile] 经营角色同步失败，保留本地缓存', error);
        });
      this.syncLevel();
      refreshMemberLevelsFromRemote().then(() => this.syncLevel());
      if (this.getTabBar)
        this.getTabBar().setData({ selected: featurePolicy.getTabBarSelectedIndex('/pages/profile/profile') });

      // 登录态与远端资料（三态：未登录 / 已登录未绑手机号 / 可交易）
      const state = authState.getAuthState();
      const cached = auth.getCachedUser() || {};
      this.setData({
        loggedIn: state.hasToken,
        authStateLevel: state.level,
        authLabel: state.label,
        loginFailed: Boolean(app && app.globalData && app.globalData.loginFailed),
        phoneMasked: state.phone ? maskPhone(state.phone) : ''
      });
      this.refreshPromotion();
      if (state.hasToken) {
        api
          .fetchMe(true)
          .then(remote => {
            this.setData({ remoteUser: remote, phoneMasked: remote.phone ? maskPhone(remote.phone) : '' });
            // 回写本地资料，供其他页面复用。
            //
            // ⚠️ 必须是「合并更新」而不是重建：saveUserProfile 内部是
            // Object.assign({}, EMPTY_PROFILE, source)，未传的字段会回落到
            // 空壳的 0 / []。若这里只挑 nickname/avatar 等字段传进去，
            // points / balance 会被整体清零 ——（礼品卡已由 applyGiftCards 独立管理，
            // 优惠券张数已由券包缓存派生，两者都不在此列）
            // 表现为「从其它页返回我的页，时光值/余额变 0」。
            // 因此先取当前缓存，再只覆盖远端明确返回的字段。
            // 昵称/头像等资料字段：以远端为唯一数据源，不回落到本地旧值，
            // 否则个人资料页修改后回到我的页仍显示旧昵称/头像。
            const latestProfile = getUserProfile();
            saveUserProfile(
              Object.assign({}, latestProfile, {
                nickname: remote.nickName || '',
                // 未授权头像时回落到默认头像，避免头像区空白
                avatar: remote.avatar || latestProfile.avatar || DEFAULT_AVATAR,
                phone: remote.phone || latestProfile.phone,
                // 资产字段以远端为准（远端缺失时保留本地值，不覆盖成 0）
                points: Number.isFinite(Number(remote.points)) ? Number(remote.points) : latestProfile.points,
                balance: Number.isFinite(Number(remote.balance))
                  ? roundMoney((Number(remote.balance) || 0) / 100)
                  : latestProfile.balance,
                // 成长值/累计消费：后端 totalSpend 为「分」，前端按「元」展示
                totalSpend: Number.isFinite(Number(remote.totalSpend))
                  ? roundMoney((Number(remote.totalSpend) || 0) / 100)
                  : latestProfile.totalSpend,
                growth: Number.isFinite(Number(remote.totalSpend))
                  ? roundMoney((Number(remote.totalSpend) || 0) / 100)
                  : latestProfile.growth,
                vipLevel: remote.vipLevel || latestProfile.vipLevel,
                region: latestProfile.region
              })
            );
            // 整页授权返回时资料可能稍后到达，不能停留在进入页面时的旧登录等级。
            const refreshedState = authState.getAuthState();
            this.setData({
              loggedIn: refreshedState.hasToken,
              authStateLevel: refreshedState.level,
              authLabel: refreshedState.label,
              phoneMasked: refreshedState.phone ? maskPhone(refreshedState.phone) : ''
            });
            // 关键：远端返回后必须重算资产卡（含时光值），
            // 否则卡片停留在 onShow 那一刻的本地旧值 ——
            // 表现为「商城显示 25、我的页仍显示 13」。
            this.refreshAssetStats();
            if (this.promotionUserId !== promotionShare.currentUserId()) this.refreshPromotion();
            // 广播给其它页面（商城 / 明细等），保证全端余额一致
            notifyPointsChanged(getPoints(), { source: 'profile-refresh' });
          })
          .catch(() => {});
        // 我的优惠券数量与优惠券列表共用同一远端刷新方法，统一只取 UNUSED 可用券。
        // 刷新成功后统一走 refreshAssetStats() 重算（口径来自券包缓存），
        // 不再由本处单独拼一份 stats，避免与 fetchMe 的重算互相覆盖。
        refreshCouponsFromRemote('UNUSED')
          .then(() => this.refreshAssetStats())
          .catch(() => {
            // 保留上一次成功结果（券包缓存未被覆盖），失败时不清零，
            // 避免把网络异常误显示为零张。
          });
        // 我的礼品卡：接口直接返回历史展示元数据，不再依赖仅上架面额接口。
        api
          .fetchMyGiftCards()
          .then(cards => this.applyGiftCards(cards))
          .catch(() => this.setData({ giftCardsLoaded: true }));
      }
      if (typeof this.syncUserCard === 'function') this.syncUserCard();

      // 运营配置：我的页功能宫格（后台可编辑）
      // 取到后按 HIDDEN_PROFILE_FUNCTIONS 过滤，未开发完成的入口不渲染。
      api
        .fetchProfileConfig()
        .then(cfg => {
          const updates = {};
          if (cfg && Array.isArray(cfg.functions) && cfg.functions.length) {
            updates.profileFunctions = filterProfileFunctions(cfg.functions);
          }
          if (cfg && Array.isArray(cfg.banners)) {
            updates.profileBanners = profileBanner.normalizeBanners(cfg.banners, api.resolveAssetUrl);
          }
          if (Object.keys(updates).length) this.setData(updates);
        })
        .catch(() => null);
    },

    // 头像加载失败（URL 失效 / 历史脏数据）：回落到默认头像，避免空白
    handleAvatarError() {
      if (this.data.userProfile && this.data.userProfile.avatar === DEFAULT_AVATAR) return;
      const next = Object.assign({}, this.data.userProfile, { avatar: DEFAULT_AVATAR });
      this.setData({ userProfile: next });
    },

    /** 打开授权弹层（供 login-guard 调用） */

    /**
     * 用户卡片点击分流：
     *   · 未登录 → 统一授权页（个人资料需登录态才能取数，直接跳会空白）
     *   · 已登录 → 跳个人资料页
     */
    handleUserCardTap() {
      if (this.data.authStateLevel === 'anonymous') {
        this.openLogin();
        return;
      }
      this.openProfileData();
    },
    /** 未登录时的登录入口：与首页和受保护操作共用整页授权。 */
    openLogin() {
      loginGuard.openLoginSheet({ reason: '登录后可查看个人资料与会员权益' });
    },

    /** 绑定手机号入口 */
    handleBindPhone() {
      loginGuard.requirePhone(null, { reason: '绑定手机号后可下单与领取优惠券' });
    },

    /** 点击卡片手机号：走手机号授权（更换/绑定），复用 handleBindPhone 的 requirePhone 链路 */
    handlePhoneTap() {
      this.handleBindPhone();
    },
    /** 静默登录失败后，用户点击提示条重试 */
    handleRetryLogin() {
      const app = getApp();
      wx.showLoading({ title: '登录中', mask: true });
      loginGuard
        .ensureSilentLogin()
        .then(() => refreshUserProfileFromRemote())
        .then(() => {
          wx.hideLoading();
          if (app && app.globalData) {
            app.globalData.loginFailed = false;
            app.globalData.loginError = '';
            if (typeof app.syncAuthState === 'function') app.syncAuthState();
          }
          wx.showToast({ title: '登录成功', icon: 'success' });
          this.onShow();
        })
        .catch(error => {
          wx.hideLoading();
          if (app && app.globalData) {
            app.globalData.loginFailed = true;
            app.globalData.loginError = (error && error.message) || '登录失败';
          }
          wx.showToast({ title: '登录失败，请稍后重试', icon: 'none' });
        });
    },
    syncLevel() {
      const meta = buildLevelMeta(getUserProfile());
      this.setData({
        vipLevel: meta.currentName,
        nextLevel: meta.nextName,
        progressCurrent: meta.currentGrowth,
        progressTarget: meta.progressTarget,
        progressPercent: meta.progressPercent
      });
    },
    refreshPromotion() {
      const userId = promotionShare.currentUserId();
      const requestId = (this.promotionRequestId || 0) + 1;
      this.promotionRequestId = requestId;
      this.promotionUserId = userId;
      this.setData({
        promotionProfile: null,
        promotionQr: '',
        promotionQrError: '',
        promotionQrLoading: Boolean(userId)
      });
      if (!userId) return Promise.resolve();

      const isCurrent = () => this.promotionRequestId === requestId && promotionShare.currentUserId() === userId;
      return promotionShare
        .fetchProfile()
        .then(promotionProfile => {
          if (!isCurrent()) return;
          this.setData({ promotionProfile });
          return loadPromotionQr(userId, promotionProfile.inviteCode).then(promotionQr => {
            if (isCurrent()) this.setData({ promotionQr });
          });
        })
        .catch(error => {
          if (isCurrent()) this.setData({ promotionQrError: (error && error.message) || '推广码加载失败' });
        })
        .finally(() => {
          if (isCurrent()) this.setData({ promotionQrLoading: false });
        });
    },
    handlePromotionQrTap() {
      const userId = promotionShare.currentUserId();
      if (!userId) return this.openLogin();
      if (this.promotionUserId !== userId) return this.refreshPromotion();
      if (this.data.promotionQr) return previewPromotionQr(this.data.promotionQr);
      if (!this.data.promotionQrLoading) return this.refreshPromotion();
    },
    handlePromotionQrError(event) {
      if (event.currentTarget.dataset.src !== this.data.promotionQr) return;
      this.setData({ promotionQr: '', promotionQrError: '推广码图片加载失败' });
    },
    /** 进入推广详情：未登录先引导登录（登录后自动续跑） */
    openPromotion(event) {
      const tab = (event && event.currentTarget && event.currentTarget.dataset.tab) || 'profile';
      loginGuard.requireLogin(() => navigate.open(`/packagePromotion/pages/promotion/promotion?tab=${tab}`), {
        reason: '登录后可查看商城推广'
      });
    },
    openProfileData() {
      loginGuard.requireLogin(
        () => {
          wx.navigateTo({ url: '/pages/profile-data/profile-data' });
        },
        { reason: '登录后可查看和编辑个人资料' }
      );
    },
    openGiftCardOrders() {
      loginGuard.requireLogin(
        () => {
          wx.navigateTo({ url: '/pages/gift-card-orders/gift-card-orders' });
        },
        { reason: '登录后可查看礼品卡订单' }
      );
    },
    /**
     * 打开「礼品卡」页。
     *
     * 不带 ?tab 参数：gift-card 页 onLoad 的默认 tab 是「buy（购买礼品卡）」。
     * 从「我的」页点卡面 /「查看更多」进入时直接落在购买 Tab，点卡面即可继续下单；
     * 「我的礼品卡」仍可在页面内切换 Tab 查看。
     */
    openGiftCards() {
      loginGuard.requireLogin(
        () => {
          wx.navigateTo({ url: '/pages/gift-card/gift-card' });
        },
        { reason: '登录后可查看礼品卡' }
      );
    },
    openGiftCardOrder(event) {
      const { id } = event.currentTarget.dataset;
      if (!id) return;
      wx.navigateTo({ url: '/pages/order-detail/order-detail?id=' + id });
    },
    openMemberRights() {
      return this.openMemberEntry();
    },
    openMemberEntry() {
      return tabBarConfig.ready(api.fetchConfig).then(() => {
        if (tabBarConfig.isMemberZoneTab()) {
          wx.switchTab({ url: tabBarConfig.getThirdTabPath() });
          return;
        }
        navigate.open('/pages/member-rights/member-rights');
      });
    },
    handleBannerError(event) {
      const index = Number(((event && event.currentTarget && event.currentTarget.dataset) || {}).index);
      if (Number.isNaN(index)) return;
      this.setData({ profileBanners: profileBanner.removeFailedBanner(this.data.profileBanners, index) });
    },
    openProfileBanner(event) {
      const index = Number(
        event && event.currentTarget && event.currentTarget.dataset && event.currentTarget.dataset.index
      );
      const item = this.data.profileBanners[index];
      if (item) return bannerTarget.openBannerTarget(item);
      return null;
    },
    openMenu() {
      wx.switchTab({ url: '/pages/menu/menu' });
    },
    /**
     * 切换身份：在「用户」与已开通的经营角色（门店/投资人/资源方）之间切换。
     * 角色中心入口已移除，身份切换收敛到用户卡片上的角色徽章。
     * 复用 roles.switchRole / switchToConsumer，开通状态仍以后端 /roles/mine 为准。
     */
    switchIdentity() {
      const currentRoleId = this.data.businessRole && this.data.businessRole.id;
      const activeRoles = getActiveRoles();
      // 首项恒为「用户」，并在用户视角时标注「（当前）」，让用户一眼知道能切回普通身份。
      const items = currentRoleId ? ['用户'] : ['用户（当前）'];
      activeRoles.forEach(role => {
        if (role.id === currentRoleId) {
          items.push(role.label + '（当前）');
        } else {
          items.push(role.label);
        }
      });
      wx.showActionSheet({
        itemList: items,
        success: ({ tapIndex }) => {
          if (tapIndex === 0) {
            if (currentRoleId) {
              switchToConsumer();
              this.syncBusinessRole();
              wx.showToast({ title: '已切换为用户', icon: 'none' });
            } else {
              wx.showToast({ title: '当前已是用户身份', icon: 'none' });
            }
            return;
          }
          const target = activeRoles[tapIndex - 1];
          if (!target) return;
          if (target.id === currentRoleId) return;
          const role = switchRole(target.id);
          if (!role) {
            wx.showToast({ title: '该角色尚未开通', icon: 'none' });
            return;
          }
          this.syncBusinessRole();
          wx.showToast({ title: '已切换为' + role.label, icon: 'none' });
        }
      });
    },
    /** 切换后回填 businessRole 与角色功能入口。 */
    syncBusinessRole() {
      const businessRole = getCurrentBusinessRole();
      this.setData({
        businessRole,
        roleFunctions: buildRoleFunctions(businessRole && businessRole.id)
      });
    },
    openRoleApply() {
      wx.navigateTo({ url: '/packageRole/role-apply/role-apply' });
    },
    openRoleFunction(event) {
      const { action } = event.currentTarget.dataset;
      const roleId = this.data.businessRole && this.data.businessRole.id;
      if (!roleId || !action) return;
      // 路由统一由 utils/roles.js 提供（与「角色工作台」共用同一份映射），
      // 避免两处各写一份导致新增功能时只改了一边（历史上「设备管理」就踩过）。
      const url = resolveRoleActionRoute(action);
      if (!url) {
        wx.showToast({ title: '该功能待接入', icon: 'none' });
        return;
      }
      wx.navigateTo({ url });
    },
    handleProfileAction(event) {
      const { id, label } = event.currentTarget.dataset;
      if (id === 'points-mall') {
        wx.navigateTo({ url: '/pages/points-mall/points-mall' });
        return;
      }
      if (id === 'balance') {
        wx.navigateTo({ url: '/pages/stored-value/stored-value' });
        return;
      }
      if (id === 'coupon' || id === 'coupon-wallet') {
        wx.navigateTo({ url: '/pages/coupon-list/coupon-list' });
        return;
      }
      if (id === 'gift') {
        this.openGiftCardOrders();
        return;
      }

      if (id === 'points') {
        wx.navigateTo({ url: '/pages/points-mall/points-mall' });
        return;
      }
      if (id === 'benefits') {
        this.openMemberEntry();
        return;
      }
      if (id === 'share') {
        wx.navigateTo({ url: '/pages/share-referral/share-referral' });
        return;
      }
      if (id === 'cooperation') {
        this.openRoleApply();
        return;
      }
      if (id === 'service') {
        wx.navigateTo({ url: '/pages/service/service' });
        return;
      }
      if (id === 'address') {
        wx.navigateTo({ url: '/packageMall/pages/address/address' });
        return;
      }
      // 活动报名 / 活动规则：跳活动规则页
      if (id === 'activity') {
        wx.navigateTo({ url: '/pages/activity-rules/activity-rules' });
        return;
      }
      // 兜底：配置了但前端未接入的入口，明确提示而不是静默无反应
      wx.showToast({ title: `${label || '功能'}暂未接入`, icon: 'none' });
    },
    showUnavailable(event) {
      const label = event.currentTarget.dataset.label || '功能';
      wx.showToast({ title: `${label}暂未接入`, icon: 'none' });
    }
  })
);
