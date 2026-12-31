const { withShare } = require('../../../utils/share');
const auth = require('../../../utils/auth');
const loginGuard = require('../../../utils/login-guard');
const promotionShare = require('../../../utils/promotion-share');
const api = require('../../../utils/promotion-api');
const { loadPromotionQr, previewPromotionQr } = require('../../../utils/promotion-qr');
const { retainWithdrawalAttempt, completeWithdrawalAttempt } = require('../../../utils/withdraw-attempt');

function showError(error) {
  wx.showToast({ title: (error && error.message) || '操作失败，请稍后重试', icon: 'none' });
}
function moneyFields(source, fields) {
  const data = { ...source };
  fields.forEach(field => {
    data[`${field}Text`] = api.fenText(data[field]);
  });
  return data;
}
function pageRecords(response) {
  return Array.isArray(response && response.records) ? response.records : [];
}
function normalizeTier(item) {
  const tier = {
    ...moneyFields(item, ['price', 'upgradeAmount', 'regionReward']),
    name: item.name || api.levelName(item.level)
  };
  ['firstRateBps', 'repeatRateBps', 'dividendRateBps'].forEach(key => {
    if (item[key] != null) tier[`${key}Text`] = `${Number(item[key]) / 100}%`;
  });
  return tier;
}

Page(
  withShare(
    {
      data: {
        tab: 'profile',
        tabs: [
          { id: 'profile', label: '推广码' },
          { id: 'fans', label: '我的粉丝' },
          { id: 'tiers', label: '推广等级' },
          { id: 'income', label: '个人收益' }
        ],
        loading: true,
        error: '',
        sectionError: '',
        profile: null,
        qr: '',
        qrError: '',
        fans: [],
        fanPage: 1,
        fanMore: false,
        tierList: [],
        purchaseOrders: [],
        purchasePage: 1,
        purchaseMore: false,
        purchaseLoading: false,
        refundingOrderNo: '',
        summary: null,
        incomeTab: 'flows',
        flows: [],
        dividends: [],
        withdrawals: [],
        incomePage: 1,
        incomeMore: false,
        inviteInput: '',
        amountInput: '',
        channels: [],
        fundChannel: '',
        pendingOrder: null,
        paying: false,
        withdrawing: false,
        listLoading: false
      },
      onLoad(options = {}) {
        if (this.data.tabs.some(tab => tab.id === options.tab)) this.setData({ tab: options.tab });
      },
      onShow() {
        const user = promotionShare.currentUserId();
        if (this.activeUserId !== user) {
          this.activeUserId = user;
          this.upgradeRequestId = null;
          this.profileRequestId = (this.profileRequestId || 0) + 1;
          this.qrRequestId = (this.qrRequestId || 0) + 1;
          this.fanRequestId = (this.fanRequestId || 0) + 1;
          this.bindingRequestId = (this.bindingRequestId || 0) + 1;
          this.binding = false;
          this.qrUserId = '';
          this.setData({
            profile: null,
            qr: '',
            qrError: '',
            fans: [],
            fanPage: 1,
            fanMore: false,
            listLoading: false,
            sectionError: '',
            inviteInput: '',
            summary: null,
            flows: [],
            dividends: [],
            withdrawals: [],
            purchaseOrders: [],
            pendingOrder: null,
            channels: [],
            fundChannel: '',
            amountInput: '',
            withdrawing: false
          });
        }
        if (user) return this.refresh();
        this.setData({
          loading: false,
          error: '',
          profile: null,
          qr: '',
          fans: [],
          summary: null,
          flows: [],
          dividends: [],
          withdrawals: []
        });
      },
      login() {
        loginGuard.requireLogin(() => this.onShow(), { reason: '登录后可使用商城推广服务' });
      },
      refresh() {
        const userId = promotionShare.currentUserId();
        const requestId = (this.profileRequestId || 0) + 1;
        this.profileRequestId = requestId;
        const isCurrent = () => requestId === this.profileRequestId && promotionShare.currentUserId() === userId;
        this.setData({ loading: true, error: '' });
        return promotionShare
          .fetchProfile()
          .then(profile => {
            if (!isCurrent()) return;
            const pendingOrder = Object.prototype.hasOwnProperty.call(profile, 'pendingOrder')
              ? profile.pendingOrder
              : api.readPendingOrder();
            api.savePendingOrder(pendingOrder);
            this.setData({
              profile: {
                ...normalizeTier({ ...profile, level: profile.promoterLevel }),
                identities: profile.identities || [],
                levelName: profile.levelName || api.levelName(profile.promoterLevel)
              },
              tierList: (profile.tiers || []).map(normalizeTier),
              loading: false,
              pendingOrder
            });
            return this.reloadSection();
          })
          .catch(error => {
            if (isCurrent()) this.setData({ loading: false, error: (error && error.message) || '推广资料加载失败' });
          });
      },
      selectTab(event) {
        this.setData({ tab: event.currentTarget.dataset.tab, error: '', sectionError: '' });
        if (this.data.profile) this.reloadSection();
      },
      reloadSection() {
        this.setData({ sectionError: '' });
        return this.loadTab().catch(error =>
          this.setData({ sectionError: (error && error.message) || '内容加载失败' })
        );
      },
      loadTab() {
        if (this.data.tab === 'profile') return this.loadQr();
        if (this.data.tab === 'fans') return this.loadFans(true);
        if (this.data.tab === 'tiers') return Promise.all([this.loadTiers(), this.loadPurchaseOrders(true)]);
        if (this.data.tab === 'income') return this.loadIncome(true);
        return Promise.resolve();
      },
      loadQr() {
        const userId = promotionShare.currentUserId();
        const profile = this.data.profile;
        if (!userId || this.activeUserId !== userId || !profile) return Promise.resolve();
        const requestId = (this.qrRequestId || 0) + 1;
        this.qrRequestId = requestId;
        this.qrUserId = '';
        this.setData({ qr: '', qrError: '' });
        const isCurrent = () => this.qrRequestId === requestId && promotionShare.currentUserId() === userId;
        return loadPromotionQr(userId, profile.inviteCode)
          .then(qr => {
            if (!isCurrent()) return;
            this.qrUserId = userId;
            this.setData({ qr });
          })
          .catch(error => {
            if (isCurrent()) this.setData({ qrError: (error && error.message) || '二维码加载失败' });
          });
      },
      qrError(event) {
        if (event.currentTarget.dataset.src !== this.data.qr) return;
        this.setData({ qr: '', qrError: '小程序码图片加载失败' });
      },
      currentQr() {
        return this.qrUserId && this.qrUserId === promotionShare.currentUserId() ? this.data.qr : '';
      },
      previewQr() {
        previewPromotionQr(this.currentQr());
      },
      saveQr() {
        const filePath = this.currentQr();
        if (!filePath) return;
        if (!wx.saveImageToPhotosAlbum) return this.previewQr();
        wx.saveImageToPhotosAlbum({
          filePath,
          success: () => wx.showToast({ title: '已保存到相册', icon: 'success' }),
          fail: () => wx.showToast({ title: '保存失败，请检查相册权限', icon: 'none' })
        });
      },
      shareQr() {
        const filePath = this.currentQr();
        if (!filePath) return;
        if (!wx.showShareImageMenu) return this.previewQr();
        wx.showShareImageMenu({ path: filePath, fail: () => this.previewQr() });
      },
      copyCode() {
        if (!this.activeUserId || this.activeUserId !== promotionShare.currentUserId()) return;
        const code = this.data.profile && this.data.profile.inviteCode;
        if (code) wx.setClipboardData({ data: code });
      },
      handleInviteInput(event) {
        this.setData({ inviteInput: event.detail.value });
      },
      submitBind() {
        const userId = promotionShare.currentUserId();
        if (!userId || this.activeUserId !== userId) return;
        if (this.data.profile && this.data.profile.parentUserId) return;
        const code = promotionShare.inviteFromOptions({ inviteCode: this.data.inviteInput });
        if (!code) return showError(new Error('请输入有效邀请码'));
        if (this.binding) return;
        this.binding = true;
        const requestId = (this.bindingRequestId || 0) + 1;
        this.bindingRequestId = requestId;
        const isCurrent = () => this.bindingRequestId === requestId && promotionShare.currentUserId() === userId;
        return api
          .bind(code)
          .then(() => {
            if (!isCurrent()) return;
            this.setData({ inviteInput: '' });
            wx.showToast({ title: '已确认邀请关系', icon: 'none' });
            return this.refresh();
          })
          .catch(error => {
            if (isCurrent()) showError(error);
          })
          .finally(() => {
            if (this.bindingRequestId === requestId) this.binding = false;
          });
      },
      loadFans(reset = false) {
        if (this.data.listLoading && !reset) return Promise.resolve();
        const current = reset ? 1 : this.data.fanPage + 1;
        const userId = promotionShare.currentUserId();
        if (!userId || this.activeUserId !== userId) return Promise.resolve();
        const requestId = (this.fanRequestId || 0) + 1;
        this.fanRequestId = requestId;
        this.setData({ listLoading: true });
        const isCurrent = () => promotionShare.currentUserId() === userId && requestId === this.fanRequestId;
        return api
          .fans(current)
          .then(result => {
            if (!isCurrent()) return;
            const records = pageRecords(result).map(row => ({ ...row, levelName: api.levelName(row.promoterLevel) }));
            const fans = reset ? records : this.data.fans.concat(records);
            this.setData({ fans, fanPage: current, fanMore: fans.length < Number(result.total || 0) });
          })
          .catch(error => {
            if (isCurrent()) this.setData({ sectionError: (error && error.message) || '粉丝加载失败' });
          })
          .finally(() => {
            if (isCurrent()) this.setData({ listLoading: false });
          });
      },
      moreFans() {
        return this.loadFans();
      },
      loadTiers() {
        const userId = auth.getUserId();
        return api
          .tiers()
          .then(tiers => auth.getUserId() === userId && this.setData({ tierList: (tiers || []).map(normalizeTier) }));
      },
      loadPurchaseOrders(reset = false) {
        if (this.data.purchaseLoading && !reset) return Promise.resolve();
        const current = reset ? 1 : this.data.purchasePage + 1;
        const userId = auth.getUserId();
        const requestId = (this.purchaseRequestId || 0) + 1;
        this.purchaseRequestId = requestId;
        this.setData({ purchaseLoading: true });
        return api
          .orders(current)
          .then(result => {
            if (auth.getUserId() !== userId || this.purchaseRequestId !== requestId) return;
            const rows = pageRecords(result).map(order => ({
              ...moneyFields(order, ['amount']),
              levelName: api.levelName(order.level),
              statusLabel: api.statusName(order.payStatus)
            }));
            const purchaseOrders = reset ? rows : this.data.purchaseOrders.concat(rows);
            this.setData({
              purchaseOrders,
              purchasePage: current,
              purchaseMore: purchaseOrders.length < Number(result.total || 0)
            });
          })
          .catch(error => {
            if (this.purchaseRequestId === requestId)
              this.setData({ sectionError: (error && error.message) || '开通记录加载失败' });
          })
          .finally(() => {
            if (this.purchaseRequestId === requestId) this.setData({ purchaseLoading: false });
          });
      },
      morePurchases() {
        return this.loadPurchaseOrders();
      },
      requestRefund(event) {
        const orderNo = event.currentTarget.dataset.orderNo;
        const order = this.data.purchaseOrders.find(item => item.orderNo === orderNo);
        if (!order || !order.refundable || !api.isPaid(order) || this.data.refundingOrderNo) return;
        wx.showModal({
          title: '申请开通费退款',
          content: '',
          editable: true,
          placeholderText: '填写原因，退款后可能恢复原等级',
          confirmText: '确认申请',
          success: result => {
            if (!result.confirm || this.data.refundingOrderNo) return;
            const reason = String(result.content || '').trim();
            if (!reason || reason.length > 200) return showError(new Error('请输入200字以内的退款原因'));
            const userId = auth.getUserId();
            this.setData({ refundingOrderNo: orderNo });
            api
              .refund(orderNo, reason)
              .then(refund => {
                if (auth.getUserId() !== userId) return;
                const status = String((refund && refund.status) || '').toUpperCase();
                wx.showToast({
                  title: ['FAILED', 'REJECTED', 'CANCELED'].includes(status)
                    ? '退款未受理，请查看订单状态'
                    : '退款已受理，请查看到账状态',
                  icon: 'none'
                });
                return this.refresh();
              })
              .catch(showError)
              .finally(() => this.setData({ refundingOrderNo: '' }));
          }
        });
      },
      openTier(event) {
        const level = event.currentTarget.dataset.level;
        const tier = this.data.tierList.find(item => item.level === level);
        if (!tier || Number(tier.upgradeAmount) <= 0 || this.data.paying) return;
        loginGuard.requirePhone(() => this.createOrder(tier), { reason: '开通推广等级需绑定手机号' });
      },
      createOrder(tier) {
        if (this.data.paying) return;
        if (this.data.pendingOrder) return showError(new Error('请先处理待支付开通订单'));
        wx.showModal({
          title: `开通${tier.name}`,
          content: `本次应付 ¥${tier.upgradeAmountText}，支付完成后由服务端确认等级。`,
          confirmText: '确认支付',
          success: result => {
            if (!result.confirm || this.data.paying) return;
            this.setData({ paying: true });
            const userId = auth.getUserId();
            const id =
              this.upgradeRequestId && this.upgradeRequestId.level === tier.level
                ? this.upgradeRequestId.id
                : api.requestId('promotion');
            this.upgradeRequestId = { level: tier.level, id };
            api
              .upgrade(tier.level, id)
              .then(order => {
                if (auth.getUserId() !== userId) throw new Error('登录账号已变化，请重试');
                if (!order || !order.orderNo) throw new Error('开通订单创建失败');
                this.upgradeRequestId = null;
                api.savePendingOrder(order);
                this.setData({ pendingOrder: order });
                return this.payOrder(order);
              })
              .catch(error => {
                showError(error);
                if (auth.getUserId() === userId) return this.refresh();
              })
              .finally(() => this.setData({ paying: false }));
          }
        });
      },
      continuePayment() {
        if (!this.data.pendingOrder || this.data.paying) return;
        this.setData({ paying: true });
        const order = this.data.pendingOrder;
        const userId = auth.getUserId();
        api
          .orderDetail(order.orderNo)
          .then(current => {
            if (auth.getUserId() !== userId) return;
            if (api.isPaid(current) || api.isClosed(current)) return this.receiveOrder(current);
            return this.payOrder(current);
          })
          .catch(showError)
          .finally(() => this.setData({ paying: false }));
      },
      cancelPendingOrder() {
        const pending = this.data.pendingOrder;
        if (!pending || this.data.paying) return;
        wx.showModal({
          title: '取消开通订单',
          content: '确认取消当前待支付的推广等级开通订单？',
          confirmText: '确认取消',
          success: result => {
            if (!result.confirm || this.data.paying) return;
            const userId = auth.getUserId();
            this.setData({ paying: true });
            api
              .cancel(pending.orderNo)
              .then(order => {
                if (auth.getUserId() !== userId) return;
                // 仅在服务端确认关单、退款或已支付后更新待处理订单。
                return this.receiveOrder(order);
              })
              .catch(showError)
              .finally(() => this.setData({ paying: false }));
          }
        });
      },
      payOrder(order) {
        const userId = auth.getUserId();
        return (api.isPaid(order) ? Promise.resolve(order) : api.launchPayment(order)).then(current => {
          if (auth.getUserId() === userId) return this.receiveOrder(current);
        });
      },
      receiveOrder(order) {
        if (api.isPaid(order) || api.isClosed(order)) {
          api.savePendingOrder(null);
          this.setData({ pendingOrder: null });
          wx.showToast({ title: api.isPaid(order) ? '等级已开通' : '开通订单已关闭', icon: 'none' });
          return this.refresh();
        }
        wx.showToast({ title: '等待服务端确认支付，可稍后继续', icon: 'none' });
      },
      loadIncome(reset = false) {
        const current = reset ? 1 : this.data.incomePage + 1;
        const tab = this.data.incomeTab;
        const requestId = (this.incomeRequestId || 0) + 1;
        this.incomeRequestId = requestId;
        const userId = auth.getUserId();
        this.setData({ listLoading: true });
        return Promise.all([
          api.summary(),
          tab === 'flows' ? api.flows(current) : tab === 'dividends' ? api.dividends(current) : api.withdrawals(current)
        ])
          .then(([summary, result]) => {
            if (auth.getUserId() !== userId || this.incomeRequestId !== requestId) return;
            const records = pageRecords(result).map(row => ({
              ...moneyFields(row, [
                'amount',
                'fee',
                'actualReceivedAmount',
                'balanceAfter',
                'performance',
                'wxAmount',
                'yeepayAmount',
                'yeepayConfirmedAmount',
                'otherAmount',
                'pendingChannelAmount',
                'pendingReturnAmount'
              ]),
              fundingLabel: api.fundingName(row.fundingStatus),
              label: api.flowName(row),
              statusLabel: api.statusName(row.status),
              levelName: api.levelName(row.tier)
            }));
            const items = reset ? records : this.data[tab].concat(records);
            const channels = ((summary || {}).channels || []).map(c => ({
              ...c,
              label: { WXPAY: '微信零钱', YEEPAY: '易宝结算卡', MOCK: '模拟渠道' }[c.fundChannel],
              amountText: api.fenText(c.availableAmount),
              frozenText: api.fenText(c.frozenAmount)
            }));
            const chosen =
              channels.find(c => c.enabled && c.fundChannel === this.data.fundChannel) ||
              channels.find(c => c.enabled && c.availableAmount > 0);
            this.setData({
              channels,
              fundChannel: chosen ? chosen.fundChannel : '',
              summary: moneyFields(summary || {}, [
                'withdrawableBalance',
                'pendingChannelAmount',
                'availableBalance',
                'frozenBalance',
                'totalIncome',
                'totalWithdrawn',
                'commissionIncome',
                'regionIncome',
                'dividendIncome'
              ]),
              [tab]: items,
              incomePage: current,
              incomeMore: items.length < Number(result.total || 0)
            });
          })
          .catch(error => {
            if (this.incomeRequestId === requestId)
              this.setData({ sectionError: (error && error.message) || '收益加载失败' });
          })
          .finally(() => {
            if (this.incomeRequestId === requestId) this.setData({ listLoading: false });
          });
      },
      selectIncomeTab(event) {
        this.setData({ incomeTab: event.currentTarget.dataset.tab, sectionError: '' });
        return this.loadIncome(true);
      },
      moreIncome() {
        if (!this.data.listLoading) return this.loadIncome();
      },
      handleAmount(event) {
        this.setData({ amountInput: event.detail.value });
      },
      selectFundChannel(event) {
        const selected = this.data.channels.find(
          c => c.fundChannel === event.currentTarget.dataset.channel && c.enabled
        );
        if (selected) this.setData({ fundChannel: selected.fundChannel, amountInput: '' });
      },
      fillAll() {
        const channel = this.data.channels.find(c => c.fundChannel === this.data.fundChannel);
        this.setData({ amountInput: channel ? channel.amountText : '' });
      },
      openOnboard() {
        const subjectId = this.data.summary && this.data.summary.subjectId;
        if (!subjectId) return showError(new Error('个人收益账户尚未建立'));
        wx.navigateTo({ url: `/packageRole/merchant-onboard/merchant-onboard?subjectId=${subjectId}&promotion=1` });
      },
      openSettleCard() {
        const subjectId = this.data.summary && this.data.summary.subjectId;
        if (!subjectId) return showError(new Error('个人收益账户尚未建立'));
        wx.navigateTo({ url: `/packageRole/settle-card/settle-card?subjectId=${subjectId}&promotion=1` });
      },
      submitWithdraw() {
        const amount = api.parseAmount(this.data.amountInput);
        const channel = this.data.channels.find(c => c.fundChannel === this.data.fundChannel && c.enabled);
        if (!amount || !channel || amount > Number(channel.availableAmount || 0))
          return showError(new Error('请输入有效金额，不能超过渠道可提现余额'));
        if (this.data.withdrawing) return;
        const userId = auth.getUserId();
        const subjectId = this.data.summary && this.data.summary.subjectId;
        if (!userId || !subjectId) return showError(new Error('个人收益账户尚未建立'));
        loginGuard.requirePhone(
          () => {
            if (this.data.withdrawing || auth.getUserId() !== userId) return;
            wx.showModal({
              title: '确认提现',
              content: `申请从${channel.label}提现 ¥${api.fenText(amount)}，提交后等待运营审核。`,
              confirmText: '确认提交',
              success: result => {
                if (
                  !result.confirm ||
                  this.data.withdrawing ||
                  auth.getUserId() !== userId ||
                  !this.data.summary ||
                  this.data.summary.subjectId !== subjectId ||
                  this.data.fundChannel !== channel.fundChannel ||
                  api.parseAmount(this.data.amountInput) !== amount
                )
                  return;
                const attempt = retainWithdrawalAttempt(userId, subjectId, channel.fundChannel, amount);
                if (!attempt) return;
                this.setData({ withdrawing: true });
                api
                  .withdraw({ amount, clientRequestId: attempt.id, fundChannel: channel.fundChannel })
                  .then(() => {
                    completeWithdrawalAttempt(attempt);
                    if (auth.getUserId() !== userId) return;
                    this.setData({ amountInput: '' });
                    wx.showToast({ title: '提现申请已提交', icon: 'none' });
                    this.setData({ incomeTab: 'withdrawals' });
                    return this.loadIncome(true);
                  })
                  .catch(error => {
                    if (auth.getUserId() === userId) showError(error);
                  })
                  .finally(() => {
                    if (auth.getUserId() === userId) this.setData({ withdrawing: false });
                  });
              }
            });
          },
          { reason: '提现需绑定手机号' }
        );
      }
    },
    { promotion: true }
  )
);
