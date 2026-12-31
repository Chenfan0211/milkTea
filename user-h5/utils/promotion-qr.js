const api = require('./promotion-api');
const promotionShare = require('./promotion-share');

async function loadPromotionQr(userId, inviteCode) {
  if (!userId || !inviteCode || promotionShare.currentUserId() !== userId) {
    throw new Error('登录账号已变化，请重试');
  }
  const result = await api.qrcode();
  if (promotionShare.currentUserId() !== userId || !result || result.inviteCode !== inviteCode) {
    throw new Error('推广码账号校验失败，请重试');
  }
  const raw = result.imageBase64;
  if (!raw) throw new Error('二维码暂未生成');

  // 使用服务端签发的微信小程序码原图，按用户隔离本地文件。
  const base64 = String(raw).replace(/^data:image\/[^;]+;base64,/, '');
  if (!wx.getFileSystemManager || !wx.env || !wx.env.USER_DATA_PATH) {
    throw new Error('暂无法读取小程序码，请重试');
  }
  const filePath = `${wx.env.USER_DATA_PATH}/promotion-code-${encodeURIComponent(userId)}.png`;
  wx.getFileSystemManager().writeFileSync(filePath, base64, 'base64');
  return filePath;
}

function previewPromotionQr(filePath) {
  if (!filePath) return;
  wx.previewImage({
    current: filePath,
    urls: [filePath],
    fail: () => {
      wx.showToast({ title: '二维码预览失败，请重试', icon: 'none' });
    }
  });
}

module.exports = { loadPromotionQr, previewPromotionQr };
