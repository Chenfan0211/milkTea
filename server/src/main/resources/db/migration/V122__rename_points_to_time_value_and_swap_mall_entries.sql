-- =============================================================
-- V122：积分术语「时光币」统一更名为「时光值」，并互换首页 / 我的页商城入口
-- =============================================================
-- 背景：
--   1. 产品统一将用户可见的积分称呼从「时光币」改为「时光值」；
--   2. 首页金刚区原「时光币商城」与「我的页」原「线上商城」互换位置：
--      · 首页第三项由「时光币商城」(points-mall) 改为「线上商城」(mall)；
--      · 「我的页」原「线上商城」(mall) 改为「时光值商城」(points-mall)，
--        并删除与「时光值商城」重复的「时光值兑换」(points) 入口。
--
-- 说明：历史 migration（V1/V2/V3/V6/V17/V53/V59/V63）中的「时光币」字样
--       属已固化历史（Flyway checksum 保护，不可回改），这里仅 UPDATE 运行
--       时生效的数据，保证线上文案与前端一致。

-- ---------- 1. 首页快捷入口：points-mall -> mall ----------
UPDATE app_config
   SET value = '[
  {"id":"coupon","label":"会员领券","icon":"/assets/icons/lucide/ticket-percent.svg"},
  {"id":"stored-value","label":"储值有礼","icon":"/assets/icons/lucide/gift.svg"},
  {"id":"mall","label":"线上商城","icon":"/assets/icons/lucide/shopping-bag.svg"},
  {"id":"service","label":"客服入口","icon":"/assets/icons/lucide/headset.svg"}
]'
 WHERE config_key = 'home_shortcuts' AND deleted = 0;

-- ---------- 2. 我的页功能入口：删 points，mall -> points-mall ----------
UPDATE app_config
   SET value = '[
  {"id":"share","label":"分享有礼","icon":"/assets/icons/lucide/share-2.svg"},
  {"id":"coupon-wallet","label":"我的券包","icon":"/assets/icons/lucide/ticket.svg"},
  {"id":"points-mall","label":"时光值商城","icon":"/assets/icons/lucide/badge-japanese-yen.svg"},
  {"id":"benefits","label":"会员权益","icon":"/assets/icons/lucide/member.svg"},
  {"id":"address","label":"收货地址","icon":"/assets/icons/lucide/map-pinned.svg"},
  {"id":"service","label":"客服中心","icon":"/assets/icons/lucide/headset.svg"},
  {"id":"activity","label":"活动报名","icon":"/assets/icons/lucide/calendar-check.svg"},
  {"id":"cooperation","label":"加盟合作","icon":"/assets/icons/lucide/handshake.svg"}
]'
 WHERE config_key = 'profile_functions' AND deleted = 0;

-- ---------- 3. 签到规则说明：时光币 -> 时光值 ----------
UPDATE app_config
   SET value = '[
  "每日签到可领取1时光值；",
  "连续签到每满7天额外获得20时光值。"
]'
 WHERE config_key = 'signin_rules' AND deleted = 0;

-- ---------- 4. 签到奖励档位：时光币 -> 时光值 ----------
UPDATE app_config
   SET value = '[
  {"id":"signin-7","days":7,"title":"20时光值","description":"连续签到7天","type":"points","amount":20}
]'
 WHERE config_key = 'signin_rewards' AND deleted = 0;

-- ---------- 5. 结算说明：时光币 -> 时光值 ----------
UPDATE app_config
   SET value = '[
  "仅按订单实付金额分账，时光值兑换与抵扣部分不参与分账",
  "收益入账后先为待结算，T+1 转为可结算，退款订单同步冲正",
  "分账比例以万分比维护，金额统一精确到分，尾差归平台"
]'
 WHERE config_key = 'settlement_notes' AND deleted = 0;

-- ---------- 6. 常见问题 FAQ：时光币 -> 时光值 ----------
UPDATE app_config
   SET value = '[
  {"id":"order-cancel","question":"如何取消订单？","answer":"在【订单】页找到对应订单，进入订单详情后可自行取消。已支付订单在门店开始制作前可申请退款，退款按原支付路径退回。"},
  {"id":"stored-value","question":"会员储值余额如何使用？","answer":"储值余额可用于本小程序内下单支付。在订单确认页选择「储值支付」即可使用，余额不可提现、不可转让。"},
  {"id":"coupon-stack","question":"优惠券为什么不能叠加？","answer":"同一订单默认仅可使用一张优惠券。部分活动商品不参与优惠券抵扣，具体适用范围以优惠券详情页展示为准。"},
  {"id":"points-expire","question":"时光值有效期是多久？","answer":"时光值存在有效期限制，过期未使用的时光值会自动失效，请在有效期内通过【时光值兑换】使用。"},
  {"id":"pickup-code","question":"取餐码在哪里查看？","answer":"下单成功后可在【订单】页或订单详情页查看取餐码。到店后向店员出示取餐码或核销二维码即可。"},
  {"id":"invoice","question":"如何开具发票？","answer":"发票功能正在接入中，如需开票可通过在线客服联系我们，提供订单号后由客服协助处理。"}
]'
 WHERE config_key = 'service_faqs' AND deleted = 0;

-- ---------- 7. 会员等级权益：生日月双倍时光币 / 时光币1.5倍 -> 时光值 ----------
-- benefits 为 JSON 数组，「时光币」出现在不同等级的不同下标，
-- 用字符串级 REPLACE 一次性替换，避免按数组下标逐个定位出错。
UPDATE member_level
   SET benefits = CAST(REPLACE(CAST(benefits AS CHAR), '时光币', '时光值') AS JSON)
 WHERE benefits LIKE '%时光币%' AND deleted = 0;

-- ---------- 8. 会员权益字典：时光币 -> 时光值 ----------
UPDATE sys_dict_item
   SET item_name = '生日月双倍时光值'
 WHERE dict_type = 'member_benefit' AND item_code = 'birthday_double_points' AND deleted = 0;

UPDATE sys_dict_item
   SET item_name = '时光值1.5倍'
 WHERE dict_type = 'member_benefit' AND item_code = 'points_1_5x' AND deleted = 0;

-- ---------- 9. 积分获取规则：时光币 -> 时光值 ----------
UPDATE points_earning_rule
   SET reward = '双倍时光值'
 WHERE code = 'birthday' AND deleted = 0;

UPDATE points_earning_rule
   SET reward = '全场3倍时光值'
 WHERE code = 'member-day' AND deleted = 0;
