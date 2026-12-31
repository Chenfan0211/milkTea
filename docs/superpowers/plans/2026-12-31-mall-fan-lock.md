# 小程序二维码锁粉与商城分佣实施计划

> 使用 subagent-driven-development 与 verification-before-completion；任务完成后核对实际测试输出。

**目标** 会员卡真实推广码、直属粉丝入口、历史有效归属继承、首次锁粉及商城订单按现有推广规则计佣。

**架构** 复用现有 PromotionIdentityService、PromotionQrService、user_fan_relation、promotion-share、商城订单快照与结算，不另建归属体系。

**需求** [确认的方案](https://chatgpt.com/space/page_ffd64a4746ac8191b89f91a77f1d2a31)

## 全局约束

- 保留当前开发分支未提交改动，禁止重置、覆盖、提交或发布其他工作。当前未跟踪推广功能是基础依赖。
- 历史归属顺序：已有商城锁粉 > 有效旧商城团长 > 旧分享邀请；一人一个直属上级，禁止自绑和循环，异常留痕，重复迁移安全。
- 客户端无法改绑；权限后台填写原因纠错；历史订单快照不追溯；游客无有效推广身份时仍 0%。
- 小程序 UI 严格遵守 user-h5/docs/design-system.md 与 AGENTS.md；使用真实微信码及现有 Lucide 图标。

## 任务 1 历史迁移与后台锁粉（server）

- [x] 阅读 V123、旧团长归属及推荐记录，确定有效性、时间和优先级，选择当前未占用的迁移编号。
- [x] 添加迁移回归测试，覆盖已锁粉不覆盖、团长优先、分享兜底、自绑/循环/无效用户、重复执行及日志。
- [x] 迁移实现读取旧关系，按优先级无覆盖写入 user_fan_relation 和日志；记录冲突与异常，确保历史绑定时间与来源可追溯，并通过预览/核查说明明确启用顺序。
- [x] 验证 PromotionIdentityService.bind 和 rebind 的权限、并发和循环规则；按需补最小改动及回归测试。

## 任务 2 我的页面与推广页（user-h5）

- [x] 添加会员卡二维码、粉丝入口、账号切换及错误状态测试；直接使用 GET /api/v1/app/promotion/qrcode 并复用真实图片转换。
- [x] 修改 pages/profile/profile.js/.wxml/.wxss 的会员卡右侧及现有粉丝入口，点击大图进入推广页，支持加载/错误/重试、未登录不暴露其他账号码。
- [x] 修改 packagePromotion/pages/promotion/promotion.js/.wxml/.wxss，复用图片预览、保存、分享与 fans 列表（统计、分页、空态、账号隔离）。
- [x] 检查用户切换与异步过期回包、长昵称布局，运行相关 node 测试与 npm run check。

## 任务 3 扫码启动（user-h5）

- [x] 扩展 mall-promotion-share.test.mjs 或已有 entry-login 测试，验证有效 scene 冷热启动落到商城，并保存待绑定参数；普通入口保持原路由。
- [x] 在 launch/entry-login/promotion-share 合适处最小改动，保留登录前邀请码和首次归属，避免多账号串码与重复锁粉，确保下单前已确认归属。
- [x] 运行启动、分享、商城 checkout 回归测试。

## 任务 4 集成核验

- [x] 检查商城归属快照及后台纠错的读取链路与订单退款不变；不新建分佣逻辑。
- [x] 运行用户端 npm run check 和已有分佣、锁粉、迁移相关 Maven 测试及静态校验，实际结果记录。
- [x] 核对 UI 与计划，说明实际微信扫码和生产历史数据迁移是否已验证。禁止未经授权部署或执行生产 SQL。

## 验证记录

- 小程序 `npm run check`、`npm run test:acceptance`、`node scripts/check-project.mjs` 通过，含新增个人中心二维码/粉丝回归及 27 条推广链路回归。
- 后端与交易联合定向 Maven：`LegacyFanInheritanceTest,PromotionFlowTest,PromotionRuleTest,MallPromotionMathTest,MallOrderServiceTest,AfterSaleRefundCompletionTest,MallPaymentTransactionTest` 共 60 条通过；H2 Flyway 成功执行 V142、V143。
- 管理后台 `pnpm typecheck` 通过；推广管理、来源标识和分佣规则 7 条回归通过。
- 迁移文件：`server/src/main/resources/db/migration/V142__fan_migration_review.sql`、`server/src/main/java/db/migration/V143__inherit_historical_fans.java`。先在生产数据库副本运行及查询核查；管理端处理待核查的循环归属。真实微信小程序体验版扫码、相册分享及真实交易闭环待环境实测；生产未迁移、未部署。
- 推广体系切换前须冻结旧团长绑定写入，确保 `app.mall.promotion.enabled=true` 的新体系与历史归属迁移同时启用。迁移后仅通过新推广管理纠正归属，避免旧体系新增或修改归属后无法覆盖已锁粉记录。

## 提交前复查（2026-12-31）

- 后台纠错先继承未物化的有效历史归属，保留真实原归属；再检查新父链是否包含有效历史归属形成循环。
- 首次扫码遇到历史循环保留运营核查记录，且不分配新邀请人；Flyway V143 遇异常时回滚，避免恢复自动提交产生部分迁移数据。
- 商城售后失败重试及同秒成功的多个退款，原退款事件记录实际佣金、区域奖励冲回额，并按事务出站事件 ID 保证财务入账顺序。整单退款后不得残留已发佣金。
- 新增历史归属/迁移四项与退款顺序两项回归均先失败后通过。上线前须保证原退款出站事件继续保留，供退款冲正和对账重放使用；生产迁移及真实资金联调仍待部署环境验证。
- 最终联合运行 server、trade-service、marketing-service、gateway 及其依赖全量 Maven 测试，1173 项通过（0 失败、0 错误、0 跳过）；小程序全量检查及后台类型检查、7 项推广管理回归通过。
