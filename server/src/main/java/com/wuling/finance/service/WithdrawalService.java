package com.wuling.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.api.PageResult;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.finance.entity.Withdrawal;
import com.wuling.finance.mapper.WithdrawalMapper;
import com.wuling.finance.port.PayoutAccountPort;
import com.wuling.finance.port.PayoutPort;
import com.wuling.subject.onboard.MerchantOnboardService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 提现闭环。
 *
 * <p>规则：所有提现申请先冻结余额并进入运营后台审核，审核通过后发起出款；
 * - 失败或驳回自动解冻对应金额；
 * - 申请时冻结金额，成功扣减，失败解冻。
 *
 * <p><b>双通道出款</b>：
 * <ul>
 *   <li>WXPAY：微信「商家转账到零钱」，按 openid 打款到零钱；</li>
 *   <li>YEEPAY：易宝「自助结算」，把经营者子商户的待结算余额结算到其结算卡。</li>
 * </ul>
 * 通道由 {@code app.pay.payout-channel} 决定，但<b>必须与资金来源渠道一致</b>
 * （微信收的钱只能微信出，易宝收的钱只能易宝出），否则会拿别处的钱垫付。
 *
 * <p><b>易宝前置闸门</b>：入驻 COMPLETED + 协议已签 + 结算卡已绑 + 该渠道可用额充足。
 * 未满足时拒绝并给出明确的补办指引，而不是等到打款失败才发现。
 */
@Service
public class WithdrawalService {

    private static final Logger log = LoggerFactory.getLogger(WithdrawalService.class);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final ObjectMapper PAYEE_JSON = new ObjectMapper();

    /** 兼容旧客户端的规则字段：0 表示无免审额度。 */
    public static final long INSTANT_LIMIT = 0L;

    public static final String APPLIED = "APPLIED";
    public static final String AUDITING = "AUDITING";
    public static final String APPROVED = "APPROVED";
    public static final String PAID = "PAID";
    public static final String REJECTED = "REJECTED";
    public static final String FAILED = "FAILED";
    /** 转账已受理、结果待定（对接微信商家转账 / 易宝结算后使用） */
    public static final String PROCESSING = "PROCESSING";

    /** 资金来源与出款渠道路由：微信收的钱走微信，易宝收的钱走易宝。 */
    public static final String PAYOUT_CHANNEL_WXPAY = "WXPAY";
    public static final String PAYOUT_CHANNEL_YEEPAY = "YEEPAY";

    private final WithdrawalMapper withdrawalMapper;
    private final LedgerService ledgerService;
    private final PayoutPort payoutPort;
    /** 易宝收款账户（结算卡）端口；未启用易宝时为空实现，不做任何校验。 */
    private final PayoutAccountPort payoutAccountPort;
    /** 入驻状态查询；未启用易宝时可缺省（单元测试构造场景）。 */
    private final ObjectProvider<MerchantOnboardService> onboardServiceProvider;
    private final ChannelBalanceService channelBalanceService;

    /** 分账明细留档（可为 null：单元测试与未启用易宝时不需要） */
    private final com.wuling.finance.mapper.WithdrawalDivideDetailMapper withdrawalDivideDetailMapper;
    /** 结算记录（读已分账订单用于留档；可为 null） */
    private final com.wuling.finance.mapper.SettlementRecordMapper settlementRecordMapper;

    /** 出款通道（与 trade-service 同名配置项）。 */
    private final String payoutChannel;
    @Value("${app.pay.yeepay.amount-settlement-enabled:false}")
    private boolean yeepayAmountSettlementEnabled;
    @Value("${app.pay.callback-secret:}")
    private String payoutProofSecret;
    @Value("${app.wx.app-id:}")
    private String wxAppId;
    private org.springframework.jdbc.core.JdbcTemplate promotionJdbc;
    private com.wuling.subject.service.StoreOperatorService operators;
    private WithdrawalDispatchTaskService dispatch;
    @org.springframework.beans.factory.annotation.Autowired
    private com.wuling.finance.yeepay.YeepayConfigReader merchantConfig;

    @org.springframework.beans.factory.annotation.Autowired
    void setWithdrawalOperators(com.wuling.subject.service.StoreOperatorService operators) { this.operators = operators; }
    @org.springframework.beans.factory.annotation.Autowired
    void setWithdrawalDispatch(WithdrawalDispatchTaskService dispatch) { this.dispatch = dispatch; }

    private String authorizedRole(Long user, Long subject, String role) {
        String normalized = role == null ? "" : role.trim().toUpperCase(java.util.Locale.ROOT);
        if (operators == null || !operators.canWithdraw(user, subject, normalized)) {
            throw new BusinessException(ResultCode.FORBIDDEN, "无权提现该主体账户");
        }
        return normalized;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setPromotionJdbc(org.springframework.jdbc.core.JdbcTemplate jdbc) { this.promotionJdbc = jdbc; }

    public WithdrawalService(WithdrawalMapper withdrawalMapper,
                             LedgerService ledgerService,
                             PayoutPort payoutPort,
                             PayoutAccountPort payoutAccountPort,
                             ObjectProvider<MerchantOnboardService> onboardServiceProvider,
                             ChannelBalanceService channelBalanceService,
                             @Value("${app.pay.payout-channel:${app.pay.channel:mock}}") String payoutChannel,
                             org.springframework.beans.factory.ObjectProvider<
                                     com.wuling.finance.mapper.WithdrawalDivideDetailMapper> divideDetailMapperProvider,
                             org.springframework.beans.factory.ObjectProvider<
                                     com.wuling.finance.mapper.SettlementRecordMapper> settlementRecordMapperProvider) {
        this.withdrawalMapper = withdrawalMapper;
        this.ledgerService = ledgerService;
        this.payoutPort = payoutPort;
        this.payoutAccountPort = payoutAccountPort;
        this.onboardServiceProvider = onboardServiceProvider;
        this.channelBalanceService = channelBalanceService;
        this.payoutChannel = payoutChannel;
        this.withdrawalDivideDetailMapper = divideDetailMapperProvider.getIfAvailable();
        this.settlementRecordMapper = settlementRecordMapperProvider.getIfAvailable();
    }

    /** 申请提现：冻结金额，全部进入运营后台审核。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Withdrawal apply(Long userId, Long subjectId, String roleType, long amount) {
        return apply(userId, subjectId, roleType, amount, null, null);
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Withdrawal apply(Long userId, Long subjectId, String roleType, long amount, String fundChannel, String requestId) {
        if (amount <= 0) throw new BusinessException(ResultCode.BAD_REQUEST, "提现金额必须大于 0");
        roleType = authorizedRole(userId, subjectId, roleType);
        boolean promotion = "PROMOTER".equals(roleType);
        String payoutChannel = fundChannel == null || fundChannel.isBlank() ? resolvePayoutChannel() : fundChannel.trim().toUpperCase(java.util.Locale.ROOT);
        if (!PAYOUT_CHANNEL_WXPAY.equals(payoutChannel) && !PAYOUT_CHANNEL_YEEPAY.equals(payoutChannel)
                && !("MOCK".equals(payoutChannel) && "MOCK".equals(resolvePayoutChannel()))) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "提现资金渠道无效");
        }
        if (requestId != null) {
            if (requestId.isBlank() || requestId.length() > 64) throw new BusinessException(ResultCode.BAD_REQUEST, "提现请求编号无效");
            promotionJdbc.update("insert ignore into promotion_withdrawal_request(user_id,client_request_id,amount,subject_id,fund_channel) values(?,?,?,?,?)",
                    userId, requestId, amount, subjectId, payoutChannel);
            java.util.Map<String,Object> previous = promotionJdbc.queryForMap("select amount,subject_id,fund_channel,withdrawal_id from promotion_withdrawal_request where user_id=? and client_request_id=? for update", userId, requestId);
            if (((Number)previous.get("amount")).longValue() != amount || previous.get("subject_id") == null
                    || ((Number)previous.get("subject_id")).longValue() != subjectId || !payoutChannel.equals(previous.get("fund_channel"))) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "提现请求编号已用于其他主体、金额或渠道");
            }
            if (previous.get("withdrawal_id") != null) return getById(((Number)previous.get("withdrawal_id")).longValue());
        }
        if (!canStartChannel(payoutChannel,payoutPort.availableChannels())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "所选提现渠道暂未启用");
        }
        // 同一账户的渠道校验与冻结串行化。
        channelBalanceService.lockPromotionAccount(subjectId);
        if ("MOCK".equals(payoutChannel) && !channelBalanceService.mockWithdrawAllowed(subjectId))
            throw new BusinessException(ResultCode.BAD_REQUEST,"主体存在真实或待核实资金，不能发起模拟提现");

        Withdrawal w = new Withdrawal();
        w.setWithdrawNo(nextNo());
        w.setUserId(userId);
        w.setSubjectId(subjectId);
        w.setRoleType(roleType);
        w.setAmount(amount);
        w.setFee(0L);
        w.setApplyTime(LocalDateTime.now());
        w.setPayoutChannel(payoutChannel);
        w.setFundChannel(payoutChannel);
        w.setStatus(APPLIED);

        if (PAYOUT_CHANNEL_YEEPAY.equals(payoutChannel)) {
            // 易宝通道：先过闸门再冻结，避免「冻了钱才发现没入驻」来回折腾
            gateYeepay(subjectId, amount, promotion);
            w.setPayeeAccountId(payoutAccountPort.defaultAccountId(subjectId));
            String parent=merchantConfig==null?null:merchantConfig.merchantNo();
            if (parent==null || parent.isBlank()) throw new BusinessException(ResultCode.BAD_REQUEST,"易宝原服务商商编未确认");
            try {
                var snapshot=(com.fasterxml.jackson.databind.node.ObjectNode)PAYEE_JSON.readTree(payoutAccountPort.snapshot(subjectId));
                w.setPayeeSnapshot(snapshot.put("yeepayParentMerchantNo",parent).toString());
            } catch (Exception e) { throw new BusinessException(ResultCode.BAD_REQUEST,"易宝收款账户凭证缺失"); }
            verifyYeepayPayee(w);
        } else if (PAYOUT_CHANNEL_WXPAY.equals(payoutChannel)) {
            String merchant = merchantConfig == null ? null : merchantConfig.wxMerchantNo();
            if (merchant == null || merchant.isBlank()) throw new BusinessException(ResultCode.BAD_REQUEST,"微信出款商户未确认");
            String recipient=wxRecipientFingerprint(userId);
            if (recipient==null) throw new BusinessException(ResultCode.BAD_REQUEST,"微信收款账户身份未确认");
            w.setPayeeSnapshot(PAYEE_JSON.createObjectNode().put("wxMerchantNo",merchant).put("wxAppId",wxAppId).put("wxOpenidFingerprint",recipient).toString());
            // 微信通道：同样要按渠道校验，防止「易宝的钱被微信出款」跨池垫付
            long wxAvailable = promotion ? channelBalanceService.promotionWithdrawable(subjectId, payoutChannel)
                    : channelBalanceService.wxpayWithdrawable(subjectId);
            if (wxAvailable < amount) {
                throw new BusinessException(ResultCode.BAD_REQUEST,
                        "微信渠道可提现余额不足，当前可提 " + wxAvailable + " 分");
            }
            if (!promotion) channelBalanceService.reconcileCheck(subjectId);
        } else if (promotion && !"MOCK".equalsIgnoreCase(payoutChannel)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "个人收益提现渠道未启用");
        }

        withdrawalMapper.insert(w);
        freeze(w, amount);
        if (requestId != null) promotionJdbc.update("update promotion_withdrawal_request set withdrawal_id=? where user_id=? and client_request_id=?", w.getId(), userId, requestId);
        if (PAYOUT_CHANNEL_YEEPAY.equals(payoutChannel)) {
            snapshotDivideDetails(w);
        }
        log.info("withdrawal apply no={} amount={} channel={} status={}",
                w.getWithdrawNo(), amount, payoutChannel, w.getStatus());
        return w;
    }

    /** 后台审核：通过则发起出款，驳回则解冻 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public Withdrawal review(Long id, boolean approve, String reason) {
        Withdrawal w = withdrawalMapper.selectByIdForUpdate(id);
        if (w == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "提现申请不存在");
        }
        if (!APPLIED.equals(w.getStatus()) && !AUDITING.equals(w.getStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "该提现申请已处理，不能重复审核");
        }
        if (approve) {
            authorizedRole(w.getUserId(), w.getSubjectId(), w.getRoleType());
            if (!java.util.Objects.equals(w.getPayoutChannel(), w.getFundChannel())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "原资金渠道与出款渠道不一致");
            }
            if (w.getPayoutChannel() == null || w.getPayoutChannel().isBlank()) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "原提现单未记录出款渠道，请驳回后重新申请");
            }
            boolean promotion = "PROMOTER".equalsIgnoreCase(w.getRoleType());
            boolean realChannel = PAYOUT_CHANNEL_YEEPAY.equalsIgnoreCase(w.getPayoutChannel())
                    || PAYOUT_CHANNEL_WXPAY.equalsIgnoreCase(w.getPayoutChannel());
            if (!canStartChannel(w.getPayoutChannel(),payoutPort.availableChannels())) {
                throw new BusinessException(ResultCode.BAD_REQUEST,"原出款渠道已停用");
            }
            if (PAYOUT_CHANNEL_YEEPAY.equalsIgnoreCase(w.getPayoutChannel()) && !yeepayAmountSettlementEnabled) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "易宝精确金额结算产品尚未启用，请联系运营确认签约能力");
            }
            if (promotion || realChannel) {
                channelBalanceService.lockPromotionAccount(w.getSubjectId());
                boolean covered = promotion ? channelBalanceService.promotionWithdrawalCovered(w.getSubjectId(), w.getPayoutChannel())
                        : channelBalanceService.withdrawalCovered(w.getSubjectId(), w.getPayoutChannel());
                if (!covered) {
                    throw new BusinessException(ResultCode.BAD_REQUEST, "提现渠道资金待清算或冲正，请核对资金后再审核");
                }
            }
            if ("MOCK".equals(w.getPayoutChannel())) {
                channelBalanceService.lockPromotionAccount(w.getSubjectId());
                if (!channelBalanceService.mockWithdrawAllowed(w.getSubjectId()))
                    throw new BusinessException(ResultCode.BAD_REQUEST,"主体存在真实或待核实资金，不能执行模拟出款");
            }
            // 审核通过：发起出款。executePayout 会据通道决定「即时到账」或「受理待回调」，
            // 并回写状态（PAID / PROCESSING / FAILED），这里不再直接置 PAID。
            w.setReviewTime(LocalDateTime.now());
            executePayout(w);
        } else {
            w.setStatus(REJECTED);
            w.setReviewTime(LocalDateTime.now());
            w.setFailureReason(reason);
            withdrawalMapper.updateById(w);
            unfreeze(w, "提现审核驳回，金额已解冻");
        }
        return w;
    }

    /** 出款失败：解冻 */
    @Transactional(rollbackFor = Exception.class)
    public Withdrawal markFailed(Long id, String reason) {
        Withdrawal w = withdrawalMapper.selectByIdForUpdate(id);
        if (w == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "提现申请不存在");
        }
        if (PAID.equals(w.getStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "已出款，不能标记失败");
        }
        if (FAILED.equals(w.getStatus())) return w;
        if (!APPLIED.equals(w.getStatus()) && !AUDITING.equals(w.getStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "已提交出款或已结束，需渠道确认结果后处理");
        }
        w.setStatus(FAILED);
        w.setFailureReason(reason);
        withdrawalMapper.updateById(w);
        unfreeze(w, "提现出款失败，金额已解冻");
        return w;
    }

    /** 按 ID 查询（供审计记录变更前状态使用） */
    public Withdrawal getById(Long id) {
        return id == null ? null : withdrawalMapper.selectById(id);
    }

    public PageResult<Withdrawal> page(long current, long size, String status) {
        LambdaQueryWrapper<Withdrawal> query = new LambdaQueryWrapper<Withdrawal>().orderByDesc(Withdrawal::getId);
        if (status != null && !status.isBlank()) {
            query.eq(Withdrawal::getStatus, status.toUpperCase());
        }
        Page<Withdrawal> page = withdrawalMapper.selectPage(new Page<>(current, size), query);
        return PageResult.of(page.getRecords(), page.getCurrent(), page.getSize(), page.getTotal());
    }

    /**
     * 小程序端「我的提现记录」：按申请人过滤。
     *
     * <p>修正历史缺陷：原实现不按 subject/user 过滤，等于把全平台提现记录
     * 返回给任意登录用户，属于越权读。此处按 {@code userId} 强过滤。
     */
    public PageResult<Withdrawal> pageByUser(Long userId, long current, long size, String status) {
        return pageByUser(userId,current,size,status,null);
    }

    public PageResult<Withdrawal> pageByUser(Long userId, long current, long size, String status,Long subjectId) {
        LambdaQueryWrapper<Withdrawal> query = new LambdaQueryWrapper<Withdrawal>()
                .eq(Withdrawal::getUserId, userId)
                .eq(subjectId!=null,Withdrawal::getSubjectId,subjectId)
                .orderByDesc(Withdrawal::getId);
        if (status != null && !status.isBlank()) {
            query.eq(Withdrawal::getStatus, status.toUpperCase());
        }
        Page<Withdrawal> page = withdrawalMapper.selectPage(new Page<>(Math.max(1L,current),Math.max(1L,Math.min(100L,size))), query);
        return PageResult.of(page.getRecords(), page.getCurrent(), page.getSize(), page.getTotal());
    }

    /** 申请提现：可用余额转入冻结余额，并写入统一台账快照。 */
    private void freeze(Withdrawal w, long amount) {
        try {
            ledgerService.post(new LedgerService.Posting(w.getSubjectId(),
                    w.getRoleType(),
                    "FREEZE",
                    amount,
                    LedgerService.BUCKET_FROZEN,
                    null,
                    null,
                    null,
                    "WITHDRAWAL",
                    w.getWithdrawNo(),
                    null,
                    "提现申请冻结"));
        } catch (LedgerService.InsufficientBalanceException e) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "可提现余额不足");
        }
    }

    /**
     * 易宝出款闸门：入驻、签约、结算卡、渠道可用额。
     *
     * <p>四项任意缺失都抛出带指引的 {@link BusinessException}——
     * 让经营者知道该去补什么，而不是只看到「提现失败」。
     */
    private void gateYeepay(Long subjectId, long amount, boolean promotion) {
        if (!yeepayAmountSettlementEnabled) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "易宝精确金额结算产品尚未启用，请联系运营确认签约能力");
        }
        MerchantOnboardService onboard = onboardServiceProvider.getIfAvailable();
        if (onboard == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "易宝出款通道未启用");
        }
        if (!onboard.isOnboarded(subjectId)) {
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    "请先完成商户入驻与协议签署，审核通过后方可提现");
        }
        if (payoutAccountPort.defaultAccountId(subjectId) == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "请先绑定结算银行卡");
        }
        long available = promotion ? channelBalanceService.promotionWithdrawable(subjectId, PAYOUT_CHANNEL_YEEPAY)
                : channelBalanceService.yeepayWithdrawable(subjectId);
        if (available < amount) {
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    "易宝渠道可提现余额不足，当前可提 " + available + " 分");
        }
    }

    /** 申请后变更收款商户或结算卡时，原提现必须退回重新申请。 */
    private PayoutPort.Payee verifyYeepayPayee(Withdrawal withdrawal) {
        try {
            String merchantNo = payoutAccountPort.yeepayMerchantNo(withdrawal.getSubjectId());
            String cardId = payoutAccountPort.yeepaySettleCardId(withdrawal.getSubjectId());
            if (merchantNo != null && !merchantNo.isBlank() && cardId != null && !cardId.isBlank()
                    && withdrawal.getPayeeAccountId() != null
                    && withdrawal.getPayeeAccountId().equals(payoutAccountPort.defaultAccountId(withdrawal.getSubjectId()))
                    && withdrawal.getPayeeSnapshot() != null) {
                JsonNode snapshot = PAYEE_JSON.readTree(withdrawal.getPayeeSnapshot());
                if (cardId.equals(snapshot.path("yeepaySettleCardId").asText())
                        && merchantNo.equals(snapshot.path("yeepayMerchantNo").asText())) {
                    String parent=snapshot.path("yeepayParentMerchantNo").asText("");
                    if (parent.isBlank() || merchantConfig==null || !parent.equals(merchantConfig.merchantNo()))
                        throw new IllegalStateException("原易宝服务商商编已变更或未确认");
                    String fingerprint = snapshot.path("cardFingerprint").asText("");
                    String name = snapshot.path("accountName").asText("");
                    JsonNode current = PAYEE_JSON.readTree(payoutAccountPort.snapshot(withdrawal.getSubjectId()));
                    if (!fingerprint.isBlank() && !name.isBlank() && fingerprint.equals(current.path("cardFingerprint").asText())
                            && name.equals(current.path("accountName").asText())) {
                        return new PayoutPort.Payee(PAYOUT_CHANNEL_YEEPAY,withdrawal.getUserId(),withdrawal.getSubjectId(),merchantNo,cardId,fingerprint,name,null,null,parent);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("提现收款快照核验失败 no={}", withdrawal.getWithdrawNo());
        }
        throw new BusinessException(ResultCode.BAD_REQUEST, "收款商户或结算卡信息未确认，请核对后重新申请提现");
    }

    /**
     * 发起出款。
     *
     * <p><b>状态收敛（资金安全核心）</b>：
     * <ul>
     *   <li>mock 通道（immediatePaid=true）→ 立即 {@link #settlePaid} 记账 + 置 PAID；</li>
     *   <li>wxpay / yeepay 通道（immediatePaid=false）→ 置 PROCESSING，等回调/查询再收敛；</li>
     *   <li>受理失败 → 置 FAILED 并自动解冻。</li>
     * </ul>
     */
    PayoutPort.Payee payeeForDispatch(Withdrawal w) {
        authorizedRole(w.getUserId(), w.getSubjectId(), w.getRoleType());
        if (PAYOUT_CHANNEL_WXPAY.equals(w.getPayoutChannel())) {
            try {
                JsonNode snapshot=PAYEE_JSON.readTree(w.getPayeeSnapshot());
                String original = snapshot.path("wxMerchantNo").asText("");
                if (original.isBlank() || merchantConfig == null || !original.equals(merchantConfig.wxMerchantNo()))
                    throw new IllegalStateException("微信出款商户已变更");
                String originalApp=snapshot.path("wxAppId").asText("");
                String originalRecipient=snapshot.path("wxOpenidFingerprint").asText("");
                if (originalApp.isBlank() || !originalApp.equals(wxAppId) || originalRecipient.isBlank()
                        || !originalRecipient.equals(wxRecipientFingerprint(w.getUserId())))
                    throw new IllegalStateException("原微信收款账户身份已变化或缺失");
                return new PayoutPort.Payee(w.getPayoutChannel(),w.getUserId(),w.getSubjectId(),original,null,null,null,originalRecipient,originalApp,null);
            } catch (Exception e) { throw new BusinessException(ResultCode.BAD_REQUEST,"微信出款商户未确认"); }
        }
        return PAYOUT_CHANNEL_YEEPAY.equals(w.getPayoutChannel()) ? verifyYeepayPayee(w)
                : new PayoutPort.Payee(w.getPayoutChannel(), w.getUserId(), w.getSubjectId(), null, null);
    }

    private String wxRecipientFingerprint(Long userId) {
        if (promotionJdbc==null || userId==null) return null;
        List<String> openids=promotionJdbc.queryForList("select open_id from app_user where id=? and deleted=0 and status=1",String.class,userId);
        if (openids.size()!=1) return null;
        return com.wuling.common.security.PayoutCardFingerprint.ofOpenid(wxAppId,openids.get(0),payoutProofSecret);
    }

    /** 审核与异步首次发送之间可能出现退款。重新锁定主体及任务，只允许资金仍有覆盖的原请求出款。 */
    @Transactional(rollbackFor = Exception.class,isolation = Isolation.READ_COMMITTED)
    public PayoutPort.Payee verifyFirstDispatch(WithdrawalDispatchTaskService.Claim claim) {
        Withdrawal w = withdrawalMapper.selectByIdForUpdate(claim.withdrawal().getId());
        if (w == null || !PROCESSING.equals(w.getStatus()) || dispatch == null || !dispatch.ownsFirstClaim(claim)) {
            throw new BusinessException(ResultCode.BAD_REQUEST,"原出款任务已失效，继续查单核对");
        }
        if (!java.util.Objects.equals(w.getWithdrawNo(),claim.withdrawal().getWithdrawNo())
                || !java.util.Objects.equals(w.getAmount(),claim.withdrawal().getAmount())
                || !java.util.Objects.equals(w.getPayoutChannel(),claim.channel())
                || !java.util.Objects.equals(w.getFundChannel(),claim.channel())) {
            throw new IllegalStateException("原提现任务与当前申请不一致");
        }
        if (PAYOUT_CHANNEL_YEEPAY.equals(claim.channel()) && !yeepayAmountSettlementEnabled) {
            throw new BusinessException(ResultCode.BAD_REQUEST,"易宝精确金额结算当前未启用");
        }
        if (!canStartChannel(claim.channel(),payoutPort.availableChannels())) {
            throw new BusinessException(ResultCode.BAD_REQUEST,"原出款渠道当前未启用");
        }
        channelBalanceService.lockPromotionAccount(w.getSubjectId());
        boolean covered = "PROMOTER".equals(w.getRoleType()) ? channelBalanceService.promotionWithdrawalCovered(w.getSubjectId(),claim.channel())
                : channelBalanceService.withdrawalCovered(w.getSubjectId(),claim.channel());
        if (!covered) throw new BusinessException(ResultCode.BAD_REQUEST,"审核后渠道资金发生变化，须重新申请提现");
        PayoutPort.Payee payee = payeeForDispatch(w);
        if (!java.util.Objects.equals(claim.merchant(),payee.yeepayMerchantNo())) {
            throw new IllegalStateException("原出款任务商编与冻结收款快照不一致");
        }
        return payee;
    }

    /** 仅在仍持有首次提交租约且本次原请求确定未发送或明确未受理时解冻。 */
    @Transactional(rollbackFor = Exception.class,isolation = Isolation.READ_COMMITTED)
    public void confirmNotSubmitted(WithdrawalDispatchTaskService.Claim claim,String reason) {
        Withdrawal w = withdrawalMapper.selectByIdForUpdate(claim.withdrawal().getId());
        if (w == null || !PROCESSING.equals(w.getStatus()) || dispatch == null || !dispatch.ownsFirstClaim(claim)) return;
        if (!java.util.Objects.equals(w.getWithdrawNo(),claim.withdrawal().getWithdrawNo())
                || !java.util.Objects.equals(w.getAmount(),claim.withdrawal().getAmount())
                || !matchesChannel(w,claim.channel())) return;
        settleFailed(w,reason,null);
    }

    private void executePayout(Withdrawal w) {
        String channel = w.getPayoutChannel() == null ? resolvePayoutChannel() : w.getPayoutChannel();
        PayoutPort.Payee payee = payeeForDispatch(w);

        if (!"MOCK".equalsIgnoreCase(channel)) {
            if (PAYOUT_CHANNEL_YEEPAY.equals(channel) && !payoutPort.verifyPayee(payee)) {
                throw new BusinessException(ResultCode.BAD_REQUEST,"易宝当前结算方向与申请收款卡无法核实，待核对后审核");
            }
            if (dispatch == null || !TransactionSynchronizationManager.isActualTransactionActive()) {
                throw new IllegalStateException("真实提现审核缺少持久化出款事务");
            }
            w.setStatus(APPROVED);
            withdrawalMapper.updateById(w);
            dispatch.enqueue(w, payee);
            return;
        }
        applyPayoutResult(w, channel, payoutPort.transfer(w.getWithdrawNo(), w.getAmount(), payee, "五零时光提现"));
    }

    private void applyPayoutResult(Withdrawal w, String channel, PayoutPort.PayoutResult result) {
        if (result == null) {
            w.setStatus(PROCESSING);
            withdrawalMapper.updateById(w);
            return;
        }
        if (!result.accepted()) {
            w.setStatus(FAILED);
            w.setFailureReason(result.failReason());
            withdrawalMapper.updateById(w);
            unfreeze(w, "提现出款受理失败，金额已解冻");
            log.warn("withdrawal payout rejected no={} channel={} reason={}",
                    w.getWithdrawNo(), channel, result.failReason());
            return;
        }

        if (result.immediatePaid() && "MOCK".equalsIgnoreCase(channel)) {
            // mock 通道：即时到账，维持原记账行为
            settlePaid(w);
            w.setStatus(PAID);
            w.setActualReceivedAmount(w.getAmount());
            w.setPayTime(LocalDateTime.now());
            withdrawalMapper.updateById(w);
        } else {
            // 真实通道：已受理，结果待定
            w.setStatus(PROCESSING);
            w.setTransferBatchNo(result.batchNo());
            w.setTransferFailMsg(result.failReason());
            withdrawalMapper.updateById(w);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void recordSubmission(String withdrawNo,String channel,PayoutPort.PayoutResult result) {
        Withdrawal w = findByNoForUpdate(withdrawNo);
        if (w != null && PROCESSING.equals(w.getStatus()) && matchesChannel(w,channel)) {
            w.setTransferBatchNo(result.batchNo());
            w.setTransferFailMsg(result.failReason());
            withdrawalMapper.updateById(w);
        }
    }

    /** 回调/查询确认到账：扣减冻结余额并置 PAID（幂等，仅 PROCESSING 可转）。 */
    @Transactional(rollbackFor = Exception.class)
    public void confirmPaid(String withdrawNo) {
        confirmPaid(withdrawNo, "MOCK", null);
    }

    /** 真实出款须由原出款渠道证明到账金额，与冻结申请金额精确匹配。 */
    @Transactional(rollbackFor = Exception.class)
    public void confirmPaid(String withdrawNo, String channel, Long amountFen) {
        confirmPaid(withdrawNo, channel, amountFen, null, null, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean confirmPaid(String withdrawNo, String channel, Long amountFen, Long actualReceivedFen, Long feeFen, String settlementNo) {
        Withdrawal w = findByNoForUpdate(withdrawNo);
        if (w == null) return false;
        if (!matchesChannel(w, channel) || (!"MOCK".equalsIgnoreCase(channel) && (!java.util.Objects.equals(w.getAmount(), amountFen)
                || actualReceivedFen == null || feeFen == null || actualReceivedFen <= 0 || feeFen < 0
                || actualReceivedFen > w.getAmount() || feeFen != w.getAmount() - actualReceivedFen
                || !validProviderSettlementNo(settlementNo)))) {
            log.error("提现到账凭证不匹配，继续冻结待核对 no={} channel={} confirmedAmount={}", withdrawNo, channel, amountFen);
            return false;
        }
        if (PAID.equals(w.getStatus()) && ("MOCK".equalsIgnoreCase(channel) || (java.util.Objects.equals(w.getProviderSettlementNo(),settlementNo)
                && java.util.Objects.equals(w.getActualReceivedAmount(),actualReceivedFen) && java.util.Objects.equals(w.getFee(),feeFen)))) return true;
        if (!"MOCK".equalsIgnoreCase(channel) && providerSettlementAlreadyAssigned(w,settlementNo)) {
            recordPayoutConflict(w,PAID,amountFen,actualReceivedFen,feeFen,settlementNo);
            return false;
        }
        if (!PROCESSING.equals(w.getStatus())) {
            log.warn("提现确认到账与本地状态冲突 no={} status={}", withdrawNo, w.getStatus());
            if (!"MOCK".equalsIgnoreCase(channel)) recordPayoutConflict(w,PAID,amountFen,actualReceivedFen,feeFen,settlementNo);
            return false;
        }
        settlePaid(w);
        w.setFee(feeFen == null ? 0L : feeFen);
        w.setActualReceivedAmount(actualReceivedFen == null ? w.getAmount() : actualReceivedFen);
        w.setProviderSettlementNo(settlementNo);
        w.setStatus(PAID);
        w.setPayTime(LocalDateTime.now());
        w.setCallbackTime(LocalDateTime.now());
        withdrawalMapper.updateById(w);
        if (dispatch != null) dispatch.terminal(w.getId(), PAID);
        return true;
    }

    /** 回调/查询确认失败：解冻并置 FAILED（幂等，仅 PROCESSING 可转）。 */
    @Transactional(rollbackFor = Exception.class)
    public void confirmFailed(String withdrawNo, String reason) {
        confirmFailed(withdrawNo, reason, "MOCK");
    }

    @Transactional(rollbackFor = Exception.class)
    public void confirmFailed(String withdrawNo, String reason, String channel) {
        confirmFailed(withdrawNo,reason,channel,null,null,null,null);
    }

    /** 已提交的真实出款失败，须凭原申请毛额、实际到账及实际费用均为零的失败证据解冻。 */
    @Transactional(rollbackFor = Exception.class)
    public boolean confirmFailed(String withdrawNo,String reason,String channel,Long amountFen,Long actualReceivedFen,Long feeFen,String settlementNo) {
        Withdrawal w = findByNoForUpdate(withdrawNo);
        if (w == null) return false;
        if (!matchesChannel(w, channel)) {
            log.error("提现失败凭证渠道不匹配，继续冻结待核对 no={} channel={}", withdrawNo, channel);
            return false;
        }
        boolean mock = "MOCK".equalsIgnoreCase(channel);
        if (!mock && (!java.util.Objects.equals(w.getAmount(),amountFen) || !Long.valueOf(0L).equals(actualReceivedFen)
                || !Long.valueOf(0L).equals(feeFen) || !validProviderSettlementNo(settlementNo))) {
            log.error("提现失败凭证金额或费用未核证，继续冻结 no={}",withdrawNo);
            return false;
        }
        if (FAILED.equals(w.getStatus()) && (mock || java.util.Objects.equals(w.getProviderSettlementNo(),settlementNo))) return true;
        if (!mock && providerSettlementAlreadyAssigned(w,settlementNo)) {
            recordPayoutConflict(w,FAILED,amountFen,actualReceivedFen,feeFen,settlementNo);
            return false;
        }
        if (!mock && FAILED.equals(w.getStatus()) && w.getProviderSettlementNo()==null) {
            // 本地曾确认未受理，后来取得同一请求明确失败凭证；仅补充证据，不重复解冻。
            w.setProviderSettlementNo(settlementNo);
            w.setActualReceivedAmount(0L);
            w.setFee(0L);
            withdrawalMapper.updateById(w);
            return true;
        }
        if (!PROCESSING.equals(w.getStatus())) {
            log.warn("提现确认失败被拒绝 no={} status={}", withdrawNo, w.getStatus());
            if (!mock && (PAID.equals(w.getStatus()) || FAILED.equals(w.getStatus())))
                recordPayoutConflict(w,FAILED,amountFen,actualReceivedFen,feeFen,settlementNo);
            return false;
        }
        settleFailed(w,reason,settlementNo);
        return true;
    }

    private boolean validProviderSettlementNo(String no) { return no != null && !no.isBlank() && no.length()<=128; }

    private boolean providerSettlementAlreadyAssigned(Withdrawal w,String no) {
        if (promotionJdbc==null) return false;
        Long count=promotionJdbc.queryForObject("select count(*) from withdrawal where payout_channel=? and provider_settlement_no=? and id<>?",Long.class,w.getPayoutChannel(),no,w.getId());
        return count!=null && count>0L;
    }

    private void recordPayoutConflict(Withdrawal w,String observed,long gross,long actual,long fee,String providerNo) {
        if (promotionJdbc == null) throw new IllegalStateException("提现冲突缺少持久化核查存储");
        // 与后续提现共享同一个资金主体锁。来源证据不会直接反记或再解冻。
        channelBalanceService.lockPromotionAccount(w.getSubjectId());
        promotionJdbc.update("insert into withdrawal_payout_conflict(withdrawal_id,subject_id,observed_status,local_status,provider_settlement_no,gross_amount,actual_amount,fee_amount,status) "
                        + "values(?,?,?,?,?,?,?,?,'OPEN') on duplicate key update id=id",
                w.getId(),w.getSubjectId(),observed,w.getStatus(),providerNo,gross,actual,fee);
    }

    private void settleFailed(Withdrawal w,String reason,String settlementNo) {
        w.setStatus(FAILED);
        w.setFailureReason(reason);
        w.setTransferFailMsg(reason);
        if (settlementNo != null) {
            w.setProviderSettlementNo(settlementNo);
            w.setActualReceivedAmount(0L);
            w.setFee(0L);
        }
        withdrawalMapper.updateById(w);
        unfreeze(w, "提现出款失败，金额已解冻");
        if (dispatch != null) dispatch.terminal(w.getId(), FAILED);
    }

    /** 按提现单号查询（内部用）。 */
    public Withdrawal findByNo(String withdrawNo) {
        return withdrawalMapper.selectOne(new LambdaQueryWrapper<Withdrawal>()
                .eq(Withdrawal::getWithdrawNo, withdrawNo));
    }

    private Withdrawal findByNoForUpdate(String withdrawNo) {
        return withdrawalMapper.selectOne(new LambdaQueryWrapper<Withdrawal>()
                .eq(Withdrawal::getWithdrawNo, withdrawNo).last("limit 1 for update"));
    }

    private boolean matchesChannel(Withdrawal withdrawal, String channel) {
        return channel != null && channel.equalsIgnoreCase(withdrawal.getPayoutChannel());
    }

    /** 出款成功：冻结余额扣减，并写入统一台账快照。 */
    private void settlePaid(Withdrawal w) {
        try {
            ledgerService.post(new LedgerService.Posting(w.getSubjectId(),
                    w.getRoleType(),
                    "WITHDRAW",
                    -w.getAmount(),
                    LedgerService.BUCKET_FROZEN,
                    null,
                    null,
                    null,
                    "WITHDRAWAL",
                    w.getWithdrawNo(),
                    null,
                    "提现出款"));
        } catch (LedgerService.InsufficientBalanceException e) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "冻结金额异常，无法出款");
        }
    }

    /** 失败/驳回：冻结金额退回可用，并写入统一台账快照。 */
    private void unfreeze(Withdrawal w, String remark) {
        try {
            ledgerService.post(new LedgerService.Posting(w.getSubjectId(),
                    w.getRoleType(),
                    "UNFREEZE",
                    -w.getAmount(),
                    LedgerService.BUCKET_FROZEN,
                    null,
                    null,
                    null,
                    "WITHDRAWAL",
                    w.getWithdrawNo(),
                    null,
                    remark));
        } catch (LedgerService.InsufficientBalanceException e) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "解冻失败：冻结金额不足");
        }
    }

    /**
     * 当前生效的出款通道。
     *
     * <p>读 {@code app.pay.payout-channel}（缺省回落 {@code app.pay.channel}），
     * 与 trade-service 的 {@code PayoutGatewayResolver} 同一口径。
     */
    /**
     * 提现申请时快照「这笔提现由哪些订单的分账支撑」。
     *
     * <p>为什么要留档：结算记录会被后续退款冲正改写（金额减少 / 状态置 CANCELED），
     * 事后再查已无法还原当时的组成。本快照只写不改，供对账与纠纷追溯。
     *
     * <p>失败不阻断提现：这是审计留档，不是资金动作。
     */
    private void snapshotDivideDetails(Withdrawal w) {
        if (withdrawalDivideDetailMapper == null || settlementRecordMapper == null) {
            return;
        }
        try {
            List<com.wuling.finance.entity.SettlementRecord> records =
                    settlementRecordMapper.selectList(
                            new LambdaQueryWrapper<com.wuling.finance.entity.SettlementRecord>()
                                    .eq(com.wuling.finance.entity.SettlementRecord::getSubjectId,
                                            w.getSubjectId())
                                    .eq(com.wuling.finance.entity.SettlementRecord::getStatus,LedgerService.SETTLE_SETTLED)
                                    .eq(com.wuling.finance.entity.SettlementRecord::getFundChannel,com.wuling.finance.entity.SettlementRecord.CHANNEL_YEEPAY)
                                    .eq(com.wuling.finance.entity.SettlementRecord::getDivideStatus,
                                            com.wuling.finance.entity.SettlementRecord.DIVIDE_SUCCESS)
                                    .orderByAsc(com.wuling.finance.entity.SettlementRecord::getSettleDate));
            String receiver=PAYEE_JSON.readTree(w.getPayeeSnapshot()).path("yeepayMerchantNo").asText("");
            String payer=merchantConfig==null?null:merchantConfig.platformMerchantNo();
            if (receiver.isBlank() || payer==null || payer.isBlank()) return;
            long remaining = w.getAmount();
            for (com.wuling.finance.entity.SettlementRecord record : records) {
                if (remaining <= 0L) {
                    break;
                }
                if (!receiver.equals(record.getDivideReceiverNo()) || !payer.equals(record.getDivideMerchantNo())
                        || record.getYeepayDivideDetailNo()==null || record.getYeepayDivideDetailNo().isBlank()) continue;
                // amount 已是退款冲正后的净权益，refundedAmount 仅用于累计审计。
                long available = Math.min(Math.max(0L, record.getAmount() == null ? 0L : record.getAmount()),
                        Math.max(0L, record.getDividedAmount() == null ? 0L : record.getDividedAmount()));
                if (promotionJdbc != null) {
                    Long previouslyAssigned = promotionJdbc.queryForObject(
                            "select coalesce(sum(d.divide_amount),0) from withdrawal_divide_detail d join withdrawal w on w.id=d.withdrawal_id "
                                    + "where d.settlement_record_id=? and w.id<>? and w.deleted=0 and w.status in ('APPLIED','AUDITING','APPROVED','PROCESSING','PAID')", Long.class, record.getId(), w.getId());
                    available -= previouslyAssigned == null ? 0L : previouslyAssigned;
                }
                if (available <= 0L) {
                    continue;
                }
                long take = Math.min(available, remaining);
                com.wuling.finance.entity.WithdrawalDivideDetail detail =
                        new com.wuling.finance.entity.WithdrawalDivideDetail();
                detail.setWithdrawalId(w.getId());
                detail.setWithdrawalNo(w.getWithdrawNo());
                detail.setSettlementRecordId(record.getId());
                detail.setOrderId(record.getOrderId());
                detail.setOrderNo(record.getOrderNo());
                detail.setDivideRequestId(record.getDivideRequestId());
                detail.setDivideAmount(take);
                detail.setDivideStatus(record.getDivideStatus());
                detail.setUniqueDivideNo(record.getUniqueDivideNo());
                withdrawalDivideDetailMapper.insert(detail);
                remaining -= take;
            }
        } catch (Exception e) {
            log.warn("提现分账明细留档失败（不影响提现）withdrawNo={} err={}",
                    w.getWithdrawNo(), e.getMessage());
        }
    }

    private String resolvePayoutChannel() {
        String configured = payoutChannel;
        if (configured == null || configured.isBlank()) {
            return PAYOUT_CHANNEL_WXPAY;
        }
        return configured.trim().toUpperCase();
    }

    public record ChannelBalance(String fundChannel, long availableAmount, boolean enabled, long frozenAmount) {
        public String getChannel() { return fundChannel; }
        public long getConfirmedBalance() { return availableAmount; }
        public long getWithdrawableBalance() { return enabled ? availableAmount : 0; }
    }

    private long channelFrozen(Long subjectId,String channel) {
        Long value = promotionJdbc == null ? 0L : promotionJdbc.queryForObject("select coalesce(sum(amount),0) from withdrawal where deleted=0 and subject_id=? and fund_channel=? and status in ('APPLIED','AUDITING','APPROVED','PROCESSING')",Long.class,subjectId,channel);
        return value == null ? 0L : value;
    }

    public List<ChannelBalance> channelBalances(Long subjectId, boolean promotion) {
        java.util.Set<String> supported = payoutPort.availableChannels();
        if ("MOCK".equals(resolvePayoutChannel())) {
            boolean enabled=canStartChannel("MOCK",supported) && channelBalanceService.mockWithdrawAllowed(subjectId);
            return List.of(new ChannelBalance("MOCK",enabled?channelBalanceService.totalAvailable(subjectId):0L,enabled,channelFrozen(subjectId,"MOCK")));
        }
        return List.of(new ChannelBalance(PAYOUT_CHANNEL_WXPAY, promotion ? channelBalanceService.promotionWithdrawable(subjectId, PAYOUT_CHANNEL_WXPAY)
                : channelBalanceService.wxpayWithdrawable(subjectId), supported.contains(PAYOUT_CHANNEL_WXPAY),channelFrozen(subjectId,PAYOUT_CHANNEL_WXPAY)),
                new ChannelBalance(PAYOUT_CHANNEL_YEEPAY, promotion ? channelBalanceService.promotionWithdrawable(subjectId, PAYOUT_CHANNEL_YEEPAY)
                : channelBalanceService.yeepayWithdrawable(subjectId), supported.contains(PAYOUT_CHANNEL_YEEPAY) && yeepayAmountSettlementEnabled,channelFrozen(subjectId,PAYOUT_CHANNEL_YEEPAY)));
    }

    /** 默认模拟环境不得与已装配的真实出款能力跨用，配置错配时停留待核证。 */
    private boolean canStartChannel(String channel,java.util.Set<String> supported) {
        if (channel==null || supported==null) return false;
        boolean mock="MOCK".equals(resolvePayoutChannel());
        return mock=="MOCK".equals(channel) && supported.contains(channel);
    }

    public List<ChannelBalance> channelBalances(Long userId, Long subjectId, String role) {
        return channelBalances(subjectId, "PROMOTER".equals(authorizedRole(userId, subjectId, role)));
    }

    public long promotionWithdrawable(Long subjectId) {
        long total = channelBalances(subjectId, true).stream().filter(ChannelBalance::enabled).mapToLong(ChannelBalance::availableAmount).sum();
        return Math.min(total, Math.max(0L, channelBalanceService.totalAvailable(subjectId)));
    }

    private String nextNo() {
        return "WD" + LocalDateTime.now().format(FMT)
                + String.format("%04d", ThreadLocalRandom.current().nextInt(10000));
    }
}
