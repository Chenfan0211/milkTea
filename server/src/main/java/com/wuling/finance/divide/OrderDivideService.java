package com.wuling.finance.divide;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.wuling.finance.entity.SettlementRecord;
import com.wuling.finance.mapper.SettlementRecordMapper;
import com.wuling.subject.onboard.MerchantOnboardService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import com.wuling.finance.port.SignedYeepayFundsClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.Comparator;
import java.util.Map;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
/**
 * 订单分账编排。
 *
 * <p><b>时机</b>：订单核销后（{@code OrderVerifiedSplitConsumer} 本地记账完成），
 * 立即把该订单的各收款方份额分到其易宝子商户账户。
 *
 * <p><b>为什么不在提现时分账</b>：一次提现可能涉及几十笔历史订单，
 * 易宝要求同订单两次分账间隔 2-3 秒，串行下来要好几分钟，
 * 且中途失败要靠断点续跑。放在核销时做，天然分散且失败易重试。
 *
 * <p><b>未入驻处理</b>：收款方尚未入驻时，钱留在平台待分账账户
 * （易宝不会自动分账），结算记录标记 {@code PENDING_ONBOARD}，
 * 入驻完成后再由 {@link #catchUpDivides} 补分。
 *
 * <p><b>幂等</b>：{@code divide_status} 是唯一防线。
 * 只有 {@code NONE / FAIL / PENDING_ONBOARD / HOLD} 可以发起分账，
 * {@code PROCESSING / SUCCESS} 一律跳过，避免重复分账造成真实资损。
 */
@Service
public class OrderDivideService {

    private static final Logger log = LoggerFactory.getLogger(OrderDivideService.class);

    private final SettlementRecordMapper settlementRecordMapper;
    private final MerchantOnboardService onboardService;
    private final RestClient serverInternalRestClient;
    /** 快照表：仅在结算记录的 order_no 为空时用于回退查询订单号。 */
    private final com.wuling.finance.mapper.SplitSnapshotMapper splitSnapshotMapper;
    private final boolean yeepayEnabled;
    /**
     * 售后期天数：核销后 N 天内不分账，避免退款时追讨已分走的资金。
     *
     * <p>0 表示不冻结（核销即分账），可用作灰度开关。
     */
    private final long holdDays;
    /**
     * 用于查订单支付渠道（{@code payment.channel}）。
     *
     * <p>为什么直接 JDBC 而不是端口：只在 {@code DIVIDE_NONE} 的历史补分
     * 这一低频路径上使用一条 count 查询，为它单独建跨域端口不划算。
     */
    private final org.springframework.jdbc.core.JdbcTemplate paymentChannelJdbcTemplate;
    /**
     * 结算卡端口：仅用于「分账时收款方是否已绑卡」的告警判断。
     *
     * <p>用 {@code ObjectProvider} 而非直接注入：未启用易宝时该端口可能
     * 不存在实现（只有 Noop），延迟获取可避免启动期依赖问题。
     */
    private final org.springframework.beans.factory.ObjectProvider<
            com.wuling.finance.port.PayoutAccountPort> payoutAccountPortProvider;
    /**
     * 平台商商编：平台主体作为分账接收方时的 {@code ledgerNo}。
     *
     * <p>平台自己就是平台商，无需入驻，直接用此配置值。
     *
     * <p><b>取值来源</b>：{@link com.wuling.finance.yeepay.YeepayConfigReader}
     * 从 {@code platform_profile.pay_config} 读取（与 trade-service 同源）。
     * 早期实现用 {@code @Value} 读环境变量，但配置存在数据库里，
     * 导致这里恒为空——平台份额的分账 {@code ledgerNo} 会变成空串被易宝拒绝。
     */
    private final com.wuling.finance.yeepay.YeepayConfigReader yeepayConfigReader;
    /** 主体查询：判断某 subjectId 是否平台主体。 */
    private final com.wuling.subject.port.SubjectQueryPort subjectQueryPort;
    private final TransactionTemplate claimTransaction;
    private String callbackSecret;

    @Value("${app.pay.callback-secret:}")
    void setCallbackSecret(String secret) { this.callbackSecret=secret; }

    public OrderDivideService(SettlementRecordMapper settlementRecordMapper,
                              MerchantOnboardService onboardService,
                              @Qualifier("internalRestClient") RestClient internalRestClient,
                              @Value("${app.pay.yeepay.channel:}") String yeepayChannel,
                              com.wuling.finance.mapper.SplitSnapshotMapper splitSnapshotMapper,
                              @Value("${app.divide.hold-days:7}") long holdDays,
                              org.springframework.jdbc.core.JdbcTemplate jdbcTemplate,
                              org.springframework.beans.factory.ObjectProvider<
                                      com.wuling.finance.port.PayoutAccountPort> payoutAccountPortProvider,
                              com.wuling.subject.port.SubjectQueryPort subjectQueryPort,
                              com.wuling.finance.yeepay.YeepayConfigReader yeepayConfigReader,
                              PlatformTransactionManager transactionManager) {
        this.settlementRecordMapper = settlementRecordMapper;
        this.onboardService = onboardService;
        this.serverInternalRestClient = internalRestClient;
        this.splitSnapshotMapper = splitSnapshotMapper;
        this.yeepayEnabled = "yeepay".equalsIgnoreCase(
                yeepayChannel == null ? "" : yeepayChannel.trim());
        this.holdDays = Math.max(0L, holdDays);
        this.paymentChannelJdbcTemplate = jdbcTemplate;
        this.payoutAccountPortProvider = payoutAccountPortProvider;
        this.yeepayConfigReader = yeepayConfigReader;
        this.subjectQueryPort = subjectQueryPort;
        this.claimTransaction = new TransactionTemplate(transactionManager);
        this.claimTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        if (this.yeepayEnabled) {
            log.info("分账售后期冻结：holdDays={}（0 表示核销即分账）", this.holdDays);
            // 平台商商编缺失是阻塞项：没它平台份额分不出去，
            // 整笔订单会卡在「部分分账」，平台自己的钱也拿不到。
            // 不 fail-fast（会影响无关的收款功能），但必须 ERROR 级暴露，
            // 避免等到运营发现提现异常时才排查。
            if (yeepayConfigReader.platformMerchantNo() == null) {
                log.error("易宝已启用但未配置平台商商编（platform_profile.pay_config 缺 "
                        + "yeepayPlatformMerchantNo）：平台份额将无法分账，"
                        + "订单会卡在部分分账状态。请在运营后台补齐后重启 server。");
            }
        }
    }

    /**
     * 订单核销后分账：按订单聚合所有已入驻的收款方，一次调用分完。
     *
     * <p><b>为什么要聚合</b>：易宝同一订单有分账次数上限（{@code OPR21006}）。
     * 若每个收款方单独调一次，5 方分账要调 5 次，容易触顶。
     *
     * <p><b>售后期冻结</b>：{@code app.divide.hold-days > 0} 时，
     * 本次只把结算记录标记为 {@code HOLD} 并写入到期时间，<b>不发起分账</b>。
     * 期间用户退款的话钱还在平台待分账账户，直接退款即可，
     * 不必向经营者追讨（避免平台垫付）。到期后由 {@code DivideRetryJob} 释放。
     *
     * @param orderId  订单 id
     * @param orderNo  订单号
     */
    public void divideForOrder(Long orderId, String orderNo) {
        if (!yeepayEnabled || orderId == null) {
            return;
        }
        List<SettlementRecord> records = settlementRecordMapper.selectList(
                new LambdaQueryWrapper<SettlementRecord>()
                        .eq(SettlementRecord::getOrderId, orderId)
                        .and(w -> w.eq(SettlementRecord::getFundChannel, SettlementRecord.CHANNEL_YEEPAY)
                                .or().isNull(SettlementRecord::getFundChannel)
                                .or().eq(SettlementRecord::getFundChannel, ""))
                        .in(SettlementRecord::getStatus,
                                List.of(LedgerServiceConstants.SETTLED, LedgerServiceConstants.SETTLEABLE)));
        records = confirmedYeepayRecords(records);
        if (records.isEmpty()) {
            return;
        }

        // 清算门禁：易宝要求「清算成功后才能分账」，核销可能早于清算。
        // 未清算时只标记，等清算通知到达再触发（见 YeepayNotifyInternalController）。
        // 直接调 divide/apply 会撞 OPR21016「订单状态不支持分账」。
        divideRecords(records);
    }

    /**
     * 补分账：主体入驻完成后，把它所有 PENDING_ONBOARD / FAIL / HOLD 的记录补分出去。
     *
     * <p>按订单分组后逐个订单调用（不同订单可以并发，但同订单必须一次分完）。
     */
    public void catchUpDivides(Long subjectId) {
        if (!yeepayEnabled || subjectId == null) {
            return;
        }
        List<SettlementRecord> pending = settlementRecordMapper.selectList(
                new LambdaQueryWrapper<SettlementRecord>()
                        .eq(SettlementRecord::getSubjectId, subjectId)
                        .and(w -> w.eq(SettlementRecord::getFundChannel, SettlementRecord.CHANNEL_YEEPAY)
                                .or().isNull(SettlementRecord::getFundChannel)
                                .or().eq(SettlementRecord::getFundChannel, ""))
                        .in(SettlementRecord::getDivideStatus,
                                List.of(SettlementRecord.DIVIDE_PENDING_ONBOARD,
                                        SettlementRecord.DIVIDE_FAIL,
                                        SettlementRecord.DIVIDE_HOLD))
                        .orderByAsc(SettlementRecord::getSettleDate));
        if (pending.isEmpty()) {
            return;
        }
        // 滤掉仍在售后期内的 HOLD：入驻完成不该绕过售后期冻结，
        // 否则「入驻完成 → 立刻分账」会重新引入垫付风险。
        List<SettlementRecord> releasable = confirmedYeepayRecords(pending).stream()
                .filter(r -> !isHoldActive(r))
                .toList();
        if (releasable.isEmpty()) {
            log.info("补分账跳过：{} 条记录均在售后期冻结中 subjectId={}",
                    pending.size(), subjectId);
            return;
        }
        log.info("补分账开始 subjectId={} 记录数={}（冻结中已跳过 {} 条）",
                subjectId, releasable.size(), pending.size() - releasable.size());
        // 按订单分组：同订单必须一次分完（受分账次数上限约束）
        Map<Long, List<SettlementRecord>> byOrder = new java.util.LinkedHashMap<>();
        for (SettlementRecord record : releasable) {
            if (record.getOrderId() == null) {
                continue;
            }
            byOrder.computeIfAbsent(record.getOrderId(), k -> new ArrayList<>()).add(record);
        }
        for (List<SettlementRecord> group : byOrder.values()) {
            divideRecords(group);
        }
    }

    /**
     * 批量补分账：扫描所有「可分但未分」的记录并重试。
     *
     * <p><b>为什么需要它</b>：{@code divide_status=FAIL} 与
     * {@code PENDING_ONBOARD} 此前只能靠「入驻完成」这一个事件触发补分。
     * 若入驻早已完成、只是分账调用当时失败（网络抖动 / 易宝限流），
     * 这笔钱会永久滞留，没有任何自动恢复路径。
     *
     * <p><b>重试时扫描这些可重试状态</b>：
     * <ul>
     *   <li>{@code FAIL}：明确失败，可安全重试；</li>
     *   <li>{@code PENDING_ONBOARD}：当时未入驻，现在可能已入驻。</li>
     * </ul>
     * <b>重试流程不碰 {@code PROCESSING}</b>：那是「已发出、结果未知」，
     * 重发会造成重复分账，由 reconcileProcessingDivides 调用 {@code divide/query} 确认。
     *
     * <p><b>按主体分组</b>：同一主体的多条记录可能属于不同订单，
     * 而不同订单可以并发；同订单必须一次分完（受分账次数上限约束），
     * 故按订单聚合后逐单调用。
     *
     * @param limit 单轮最多处理的结算记录数，避免一次拉太多拖慢任务
     * @return 实际尝试分账的订单数
     */
    public int retryPendingDivides(int limit) {
        if (!yeepayEnabled) {
            return 0;
        }
        int cap = Math.max(1, Math.min(limit, 500));
        // 所有可重试类别按最后处理时间共同排队。长期未入驻/失败的前 200 条不能饿死已清算、冻结到期的新任务。
        List<SettlementRecord> candidates=settlementRecordMapper.selectList(
                new LambdaQueryWrapper<SettlementRecord>()
                        .and(w -> w.eq(SettlementRecord::getFundChannel, SettlementRecord.CHANNEL_YEEPAY)
                                .or().isNull(SettlementRecord::getFundChannel)
                                .or().eq(SettlementRecord::getFundChannel, ""))
                        .isNotNull(SettlementRecord::getOrderId)
                        .gt(SettlementRecord::getAmount,0L)
                        .in(SettlementRecord::getStatus,List.of(LedgerServiceConstants.SETTLED,LedgerServiceConstants.SETTLEABLE))
                        .and(w->w.in(SettlementRecord::getDivideStatus,List.of(SettlementRecord.DIVIDE_FAIL,SettlementRecord.DIVIDE_PENDING_ONBOARD,SettlementRecord.DIVIDE_PENDING_CLEARING))
                                .or(g->g.eq(SettlementRecord::getDivideStatus,SettlementRecord.DIVIDE_HOLD).le(SettlementRecord::getDivideHoldUntil,LocalDateTime.now()))
                                .or(g->g.and(h->h.isNull(SettlementRecord::getDivideStatus).or().eq(SettlementRecord::getDivideStatus,SettlementRecord.DIVIDE_NONE))
                                        .le(SettlementRecord::getSettleDate,LocalDate.now().minusDays(1))))
                        .orderByAsc(SettlementRecord::getUpdateTime).orderByAsc(SettlementRecord::getId).last("limit "+cap));

        if (candidates.isEmpty()) {
            return 0;
        }
        // 按订单聚合：同订单一次分完，避免撞易宝的分账次数上限
        Map<Long, List<SettlementRecord>> byOrder = new java.util.LinkedHashMap<>();
        for (SettlementRecord record : confirmedYeepayRecords(candidates)) {
            byOrder.computeIfAbsent(record.getOrderId(), k -> new ArrayList<>()).add(record);
        }
        int attempted = 0;
        for (List<SettlementRecord> group : byOrder.values()) {
            try {
                divideRecords(group);
                attempted++;
            } catch (Exception e) {
                // 单个订单失败不影响其他订单
                log.warn("补分账重试失败 orderId={} err={}",
                        group.get(0).getOrderId(), e.getMessage());
            }
        }
        for(SettlementRecord candidate:candidates) {
            // 只调整未领取任务的排队时间，已提交请求由 PROCESSING 原号查询任务管理。
            paymentChannelJdbcTemplate.update("update settlement_record set update_time=current_timestamp where id=? and (divide_status is null or divide_status in ('NONE','FAIL','PENDING_ONBOARD','PENDING_CLEARING','HOLD'))",candidate.getId());
        }
        log.info("分账重试任务完成 候选记录={} 易宝订单={} 尝试={} ",
                candidates.size(), byOrder.size(), attempted);
        return attempted;
    }

    /**
     * 处理易宝清算结果通知。
     *
     * <p>易宝要求「清算成功后才能分账/退款」。核销时若清算未完成，
     * 分账会被标记为 {@code PENDING_CLEARING} 并停在原地；
     * 本方法在清算通知到达后把该订单的记录转为可分割，并立即触发分账。
     *
     * <p><b>幂等</b>：易宝会重试通知最多 9 次。重复调用只是把
     * {@code clearing_status} 再置一次 SUCCESS 并重跑分账，
     * 而分账本身的 {@code divide_status} 状态机保证不会重复分账。
     *
     * @param orderNo 商户订单号
     */
    public void onClearingSuccess(String orderNo) {
        if (orderNo == null || orderNo.isBlank()) return;
        // 回调可能早于核销，或者本地转发重复/丢失。回调只是唤醒：所有资金释放以原支付查单证据为准。
        List<SettlementRecord> records=confirmedYeepayRecords(settlementRecordMapper.selectList(
                new LambdaQueryWrapper<SettlementRecord>().eq(SettlementRecord::getOrderNo,orderNo)));
        if (!records.isEmpty()) divideRecords(records);
    }

    /**
     * 统计「已分账成功但收款方未绑定结算卡」的结算记录数。
     *
     * <p>用于运营告警：这些钱已到经营者子商户待结算账户，但经营者提不出来。
     * 逐条 warn 会被日志淹没，汇总成数字后由 {@code DivideRetryJob} 定期上报。
     *
     * <p>实现上做了上限保护（最多扫 500 条），避免大表全表扫拖慢定时任务；
     * 返回 500 即视为「远超阈值」，足够触发告警。
     */
    public long countDividedWithoutSettleCard() {
        if (!yeepayEnabled) {
            return 0L;
        }
        List<SettlementRecord> divided = settlementRecordMapper.selectList(
                new LambdaQueryWrapper<SettlementRecord>()
                        .eq(SettlementRecord::getDivideStatus, SettlementRecord.DIVIDE_SUCCESS)
                        .gt(SettlementRecord::getDividedAmount, 0L)
                        .orderByDesc(SettlementRecord::getId)
                        .last("limit 500"));
        if (divided.isEmpty()) {
            return 0L;
        }
        // 按主体去重，避免同一主体多条记录被重复计数（告警关注「多少个经营者」）
        java.util.Set<Long> subjectIds = new java.util.HashSet<>();
        for (SettlementRecord record : divided) {
            if (record.getSubjectId() != null) {
                subjectIds.add(record.getSubjectId());
            }
        }
        long missing = 0L;
        for (Long subjectId : subjectIds) {
            if (!hasSettleCard(subjectId)) {
                missing++;
            }
        }
        return missing;
    }

    /**
     * 收款方是否已绑定结算卡。
     *
     * <p>仅用于告警判断，<b>不阻断分账</b>——按产品决定「入驻完成即分账」，
     * 未绑卡时钱进子商户待结算账户，等经营者绑卡后即可提现。
     */
    private boolean hasSettleCard(Long subjectId) {
        try {
            com.wuling.finance.port.PayoutAccountPort port =
                    payoutAccountPortProvider.getIfAvailable();
            return port != null && port.defaultAccountId(subjectId) != null;
        } catch (Exception e) {
            // 查询失败按「有卡」处理，避免日志被误报淹没
            return true;
        }
    }

    /**
     * 判断订单是否为易宝收款渠道。
     *
     * <p><b>为什么必须判断</b>：{@code payment} 表记录每笔支付的实际通道。
     * {@code DIVIDE_NONE} 的记录里既有「易宝启用前核销的历史单」（微信收的钱，
     * 本来就不需要分账），也有「易宝启用后漏分的单」。
     * 若不区分就统一分账，会把微信渠道的钱也分给经营者——真正的重复付钱。
     *
     * <p>查不到支付记录时返回 false（保守跳过）：宁可漏分待人工，
     * 不可错分造成资损。
     */
    private boolean isYeepayOrder(String orderNo) {
        if (orderNo == null || orderNo.isBlank()) {
            return false;
        }
        try {
            Integer count = paymentChannelJdbcTemplate.queryForObject(
                    "select count(*) from payment "
                            + "where order_no = ? and UPPER(channel) = 'YEEPAY' and deleted = 0 "
                            + "and standard_status in ('PAID','REFUNDING','REFUNDED') and (biz_type='ORDER' or biz_type is null)",
                    Integer.class, orderNo);
            return count != null && count > 0;
        } catch (Exception e) {
            log.warn("查询订单支付渠道失败，保守跳过分账 orderNo={} err={}",
                    orderNo, e.getMessage());
            return false;
        }
    }

    /**
     * 对一组结算记录（同一订单）发起分账。
     *
     * <p>抽出来是为了让核销链路与补分账链路共用同一段逻辑。
     */
    private List<SettlementRecord> confirmedYeepayRecords(List<SettlementRecord> records) {
        Map<String, Boolean> legacyProof = new HashMap<>();
        return records.stream().filter(record -> {
            String channel = record.getFundChannel();
            if (channel != null && !channel.isBlank()) return SettlementRecord.CHANNEL_YEEPAY.equalsIgnoreCase(channel);
            // 仅历史缺失渠道标签的记录允许回查真实已支付的易宝交易作为证明。
            String orderNo = resolveOrderNo(record);
            return orderNo != null && legacyProof.computeIfAbsent(orderNo, this::isYeepayOrder);
        }).toList();
    }

    private boolean isSettled(SettlementRecord record) {
        return LedgerServiceConstants.SETTLED.equals(record.getStatus()) || LedgerServiceConstants.SETTLEABLE.equals(record.getStatus());
    }

    private boolean clearingReady(SettlementRecord record) {
        return SettlementRecord.CLEARING_SUCCESS.equals(record.getClearingStatus());
    }

    private void divideRecords(List<SettlementRecord> records) {
        records = confirmedYeepayRecords(records);
        if (records.isEmpty()) return;
        String orderNo = resolveOrderNo(records.get(0));
        if (orderNo == null) return;
        if (records.stream().anyMatch(r->isSettled(r) && isDivisible(r) && r.getAmount()!=null && r.getAmount()>0L && !clearingReady(r))) {
            if (!verifyAndMarkClearing(orderNo,records)) {
                for(SettlementRecord record:records) if (isDivisible(record) && !clearingReady(record)) markPendingClearing(record);
                return;
            }
        }
        // 禁用通道时仍可核证历史清算通知，但不得触发新的真实分账。
        if (!yeepayEnabled) return;
        Map<String, List<DivideItem>> priorRequests = new LinkedHashMap<>();
        List<DivideItem> fresh = new ArrayList<>();
        for (SettlementRecord record : records) {
            if (!isSettled(record) || !isDivisible(record) || record.getAmount() == null || record.getAmount() <= 0L) continue;
            // 订单分账触发丢失、重复清算回调、历史重试，都不能绕过或重新延长原售后冻结到期日。
            if (holdDays>0) {
                LocalDateTime holdUntil=record.getDivideHoldUntil();
                if (holdUntil==null) holdUntil=(record.getCreateTime()!=null?record.getCreateTime()
                        :record.getSettleDate()!=null?record.getSettleDate().atStartOfDay():LocalDateTime.now()).plusDays(holdDays);
                if (holdUntil.isAfter(LocalDateTime.now())) { markHold(record,holdUntil);continue; }
            }
            if (!clearingReady(record)) {
                markPendingClearing(record);
                continue;
            }
            String receiverNo = receiverMerchantNo(record);
            if (receiverNo == null || receiverNo.isBlank()) {
                markPendingOnboard(record);
                continue;
            }
            if (!isPlatformSubject(record.getSubjectId()) && !hasSettleCard(record.getSubjectId())) {
                log.warn("分账收款方尚未绑定结算卡 subjectId={} orderNo={} amount={}",
                        record.getSubjectId(), orderNo, record.getAmount());
            }
            DivideItem item = new DivideItem(record, receiverNo);
            String previous = record.getDivideRequestId();
            if (previous == null || previous.isBlank()) fresh.add(item);
            else priorRequests.computeIfAbsent(previous, key -> new ArrayList<>()).add(item);
        }
        for (Map.Entry<String, List<DivideItem>> previous : priorRequests.entrySet()) {
            dispatchDivide(orderNo, previous.getValue(), previous.getKey(), true);
        }
        if (!fresh.isEmpty()) dispatchDivide(orderNo, fresh, stableRequestId(orderNo, fresh), false);
    }

    private record ClearingProof(String merchant,long available) { }

    private ClearingProof clearingProof(String orderNo,List<SettlementRecord> records) {
        try {
            List<Map<String,Object>> paid=paymentChannelJdbcTemplate.queryForList("select channel,fund_merchant_no,transaction_id,amount from payment where order_no=? "
                    + "and deleted=0 and (biz_type='ORDER' or biz_type is null) and standard_status in ('PAID','REFUNDING','REFUNDED') order by id desc limit 2",orderNo);
            if (paid.size()!=1 || !"YEEPAY".equalsIgnoreCase(String.valueOf(paid.get(0).get("channel")))) return null;
            var payment=paid.get(0);
            if (!(payment.get("fund_merchant_no") instanceof String merchant) || merchant.isBlank()
                    || !(payment.get("transaction_id") instanceof String transaction) || transaction.isBlank()
                    || !(payment.get("amount") instanceof Number number) || number.longValue()<=0L) return null;
            if (records.stream().anyMatch(r->r.getDivideMerchantNo()!=null && !r.getDivideMerchantNo().isBlank() && !merchant.equals(r.getDivideMerchantNo()))) return null;
            long amount=number.longValue();
            Map<String,Object> result=SignedYeepayFundsClient.post(serverInternalRestClient,callbackSecret,"/internal/yeepay/order/clearing/query",
                    Map.of("orderNo",orderNo,"merchantNo",merchant,"transactionId",transaction,"amount",amount));
            if (!Boolean.TRUE.equals(result.get("confirmed")) || !orderNo.equals(result.get("orderNo")) || !merchant.equals(result.get("merchantNo"))
                    || !transaction.equals(result.get("transactionId")) || !Long.valueOf(amount).equals(exactFen(result.get("amount")))) return null;
            Long available=exactFen(result.get("availableAmount"));
            return available!=null && available>=0 && available<=amount ? new ClearingProof(merchant,available):null;
        } catch (RuntimeException e) {
            log.warn("订单原支付清算证据暂未核实 orderNo={}",orderNo);
            return null;
        }
    }

    private Long exactFen(Object value) {
        try { return value==null?null:new java.math.BigDecimal(value.toString()).longValueExact(); }
        catch (ArithmeticException | NumberFormatException e) { return null; }
    }

    private boolean verifyAndMarkClearing(String orderNo,List<SettlementRecord> records) {
        ClearingProof proof=clearingProof(orderNo,records);
        if (proof==null) return false;
        return Boolean.TRUE.equals(claimTransaction.execute(transaction -> {
            for (SettlementRecord record:records) {
                if (clearingReady(record)) continue;
                SettlementRecord patch=new SettlementRecord();
                patch.setClearingStatus(SettlementRecord.CLEARING_SUCCESS);
                LambdaUpdateWrapper<SettlementRecord> condition=new LambdaUpdateWrapper<SettlementRecord>()
                        .eq(SettlementRecord::getId,record.getId())
                        .and(w->w.isNull(SettlementRecord::getDivideMerchantNo).or().eq(SettlementRecord::getDivideMerchantNo,"").or().eq(SettlementRecord::getDivideMerchantNo,proof.merchant()));
                if (settlementRecordMapper.update(patch,condition)!=1) throw new IllegalStateException("原清算证据更新失败");
                record.setClearingStatus(SettlementRecord.CLEARING_SUCCESS);
            }
            return true;
        }));
    }

    /** 不同接收记录集合拥有不同幂等号；顺序变化不改变请求号。 */
    private String stableRequestId(String orderNo, List<DivideItem> items) {
        StringBuilder fingerprint = new StringBuilder(orderNo);
        items.stream().sorted(Comparator.comparing(item -> item.record().getId())).forEach(item ->
                fingerprint.append('|').append(item.record().getId()).append(':')
                        .append(item.merchantNo()).append(':').append(item.record().getAmount()));
        // DV2 合并相同接收商编；历史 DV 幂等号仍按原逐记录明细处理。
        return "DV2" + UUID.nameUUIDFromBytes(fingerprint.toString().getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "");
    }

    private boolean aggregatedRequest(String requestId) { return requestId!=null && requestId.length()==35 && requestId.startsWith("DV2"); }

    /** 在数据库短事务领取完整请求集合；外部调用放在事务之外。 */
    private boolean claimDivide(List<DivideItem> items, String requestId, String merchantNo, boolean retryExisting) {
        try {
            return Boolean.TRUE.equals(claimTransaction.execute(transaction -> {
                Long orderId = items.get(0).record().getOrderId();
                var order=paymentChannelJdbcTemplate.queryForList("select status,refund_status from orders where id=? and deleted=0 for update",orderId);
                if (order.size()!=1 || List.of("CANCELED","REFUNDED").contains(order.get(0).get("status")) || "PENDING".equalsIgnoreCase(String.valueOf(order.get(0).get("refund_status")))) return false;
                Long pendingRefund=paymentChannelJdbcTemplate.queryForObject("select count(*) from refund r join orders o on o.id=r.order_id "
                        + "where r.order_id=? and r.deleted=0 and (r.status='REFUNDING' or (r.status='SUCCESS' and exists(select 1 from split_snapshot s "
                        + "join funding_hardening_cutover c on c.id=1 where s.order_id=r.order_id and s.deleted=0 "
                        + "and ((o.funding_settlement_paid is not null and not exists(select 1 from fund_settlement_included_refund i where i.order_id=o.id and CAST(i.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)))) "
                        + "or (o.funding_settlement_paid is null and r.complete_time>=s.create_time and ((s.promotion_rule_version is not null and r.id>coalesce(o.promotion_settlement_refund_max_id,0)) "
                        + "or (s.promotion_rule_version is null and r.complete_time>=c.order_refund_effective_time)))) "
                        + "and ((s.promotion_rule_version is not null and not exists(select 1 from promotion_refund_posting p where CAST(p.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256)))) "
                        + "or (s.promotion_rule_version is null and not exists(select 1 from fund_order_refund_target t where CAST(t.refund_no AS BINARY(256))=CAST(r.refund_no AS BINARY(256))))))))",Long.class,orderId);
                if (pendingRefund==null || pendingRefund>0L) return false;
                Long conflict=paymentChannelJdbcTemplate.queryForObject("select count(*) from refund_dispatch_history where order_no=? and review_status='CONFLICT'",Long.class,resolveOrderNo(items.get(0).record()));
                if (conflict==null || conflict>0L) return false;
                List<SettlementRecord> locked = settlementRecordMapper.selectByOrderIdForUpdate(orderId);
                Map<Long, SettlementRecord> byId = new HashMap<>();
                Set<Long> existingRequestIds = new HashSet<>();
                Set<Long> requestedIds = new HashSet<>();
                for (SettlementRecord row : locked) {
                    byId.put(row.getId(), row);
                    if (requestId.equals(row.getDivideRequestId())) existingRequestIds.add(row.getId());
                    if (SettlementRecord.DIVIDE_PROCESSING.equals(row.getDivideStatus()) || "REVIEW".equals(row.getDivideStatus())) return false;
                }
                for (DivideItem item : items) {
                    SettlementRecord row = byId.get(item.record().getId());
                    if (row == null || !isSettled(row) || !isDivisible(row) || !clearingReady(row)
                            || !java.util.Objects.equals(row.getAmount(), item.record().getAmount())
                            || !java.util.Objects.equals(row.getSubjectId(), item.record().getSubjectId())
                            || !java.util.Objects.equals(row.getFundChannel(), item.record().getFundChannel())
                            || !java.util.Objects.equals(row.getDivideRequestId(), item.record().getDivideRequestId())) return false;
                    if (row.getDivideMerchantNo() != null && !merchantNo.equals(row.getDivideMerchantNo())) return false;
                    if (retryExisting && (row.getDivideRequestedAmount()==null || row.getDivideMerchantNo()==null || row.getDivideReceiverNo()==null)) return false;
                    if (row.getDivideRequestedAmount() != null
                            && (!row.getDivideRequestedAmount().equals(row.getAmount())
                            || !merchantNo.equals(row.getDivideMerchantNo())
                            || !item.merchantNo().equals(row.getDivideReceiverNo()))) return false;
                    requestedIds.add(row.getId());
                }
                // 历史请求号只能完整重试其原成员集合，禁止用相同号发送不同接收者。
                if (retryExisting && !existingRequestIds.equals(requestedIds)) {
                    log.warn("历史分账请求集合不完整，拒绝变更旧幂等号 requestId={} expected={} ready={}", requestId, existingRequestIds, requestedIds);
                    return false;
                }
                if (!retryExisting && !existingRequestIds.isEmpty()) return false;
                for (DivideItem item : items) {
                    SettlementRecord change = new SettlementRecord();
                    change.setId(item.record().getId());
                    change.setDivideStatus(SettlementRecord.DIVIDE_PROCESSING);
                    change.setDivideRequestId(requestId);
                    change.setDivideRequestedAmount(item.record().getAmount());
                    change.setDivideMerchantNo(merchantNo);
                    change.setDivideReceiverNo(item.merchantNo());
                    if (settlementRecordMapper.updateById(change) != 1) throw new IllegalStateException("分账领取失败 recordId=" + change.getId());
                }
                return true;
            }));
        } catch (Exception e) {
            log.warn("分账批次领取未完成 requestId={} err={}", requestId, e.getMessage());
            return false;
        }
    }

    private void dispatchDivide(String orderNo, List<DivideItem> items, String requestId, boolean retryExisting) {
        if (items.isEmpty()) return;
        // 新格式的请求号与请求明细都按记录 ID 排序，重试时保持完整请求稳定。
        // 已有的旧格式请求号继续使用原集合，避免改变历史幂等语义。
        String stable=stableRequestId(orderNo,items);
        if (!retryExisting || requestId.equals(stable) || requestId.equals("DV"+stable.substring(3))) {
            items = items.stream().sorted(Comparator.comparing(item -> item.record().getId())).toList();
        }
        String merchantNo = originalMerchantNo(orderNo, items);
        if (merchantNo == null || !merchantNo.equals(yeepayConfigReader.platformMerchantNo())) return;
        ClearingProof proof=clearingProof(orderNo,items.stream().map(DivideItem::record).toList());
        long total=items.stream().mapToLong(item->item.record().getAmount()).sum();
        if (proof==null || !merchantNo.equals(proof.merchant()) || proof.available()<total || !claimDivide(items,requestId,merchantNo,retryExisting)) return;
        List<Map<String, Object>> receivers = new ArrayList<>();
        boolean aggregate=aggregatedRequest(requestId);
        Map<String,Long> grouped=new LinkedHashMap<>();
        for(DivideItem item:items) grouped.merge(item.merchantNo(),item.record().getAmount(),Math::addExact);
        if (aggregate) grouped.forEach((receiver,amount)->receivers.add(Map.of("ledgerNo",receiver,"amountFen",amount,"description","订单结算")));
        else for (DivideItem item : items) receivers.add(Map.of("ledgerNo", item.merchantNo(), "amountFen", item.record().getAmount(), "description", "订单结算"));
        Map<String, Object> body = Map.of("orderId", orderNo, "merchantNo", merchantNo,
                "divideRequestId", requestId, "receivers", receivers);
        try {
            Map<String, Object> result = SignedYeepayFundsClient.post(serverInternalRestClient,callbackSecret,"/internal/yeepay/divide",body);
            boolean accepted = result != null && Boolean.TRUE.equals(result.get("accepted"));
            if (result == null) return;
            String status=String.valueOf(result.get("status"));
            List<ReceiverAmount> expectedReceivers=receivers.stream().map(r->new ReceiverAmount((String)r.get("ledgerNo"),((Number)r.get("amountFen")).longValue())).toList();
            boolean completeProof=completeBatchProof(result,expectedReceivers,status);
            boolean success = accepted && "SUCCESS".equals(status) && completeProof;
            boolean failure="FAIL".equals(status) && completeProof;
            for (DivideItem item : items) {
                // 仅更新本次真实发送的接收记录；未入驻、未清算、非易宝等记录不得被标成成功。
                long expected=aggregate?grouped.get(item.merchantNo()):item.record().getAmount();
                String detailNo = success ? matchedDetail(result, item.merchantNo(),expected) : null;
                long sameReceiver = items.stream().filter(i -> i.merchantNo().equals(item.merchantNo())
                        && i.record().getAmount().equals(item.record().getAmount())).count();
                if (detailNo != null && (aggregate || sameReceiver == 1)) {
                    confirmDivide(item.record(), requestId, item.record().getAmount(), detailNo, result);
                } else if (failure && matchedFailure(result,item.merchantNo(),expected)) {
                    markDivideFailed(item.record(), requestId);
                }
            }
            log.info("订单分账请求结果 orderNo={} requestId={} 接收方数={} accepted={} success={}",
                    orderNo, requestId, items.size(), accepted, success);
        } catch (Exception e) {
            // 网络异常保持 PROCESSING；不能换号重发结果未知的真实资金请求。
            log.error("订单分账调用异常 orderNo={} requestId={} err={}", orderNo, requestId, e.getMessage());
        }
    }

    private String originalMerchantNo(String orderNo, List<DivideItem> items) {
        java.util.Set<String> saved = new java.util.HashSet<>();
        for (DivideItem item : items) {
            String merchant = item.record().getDivideMerchantNo();
            if (merchant != null && !merchant.isBlank()) saved.add(merchant);
        }
        if (saved.size() > 1) return null;
        List<String> payments = paymentChannelJdbcTemplate.queryForList("select case when UPPER(channel)='YEEPAY' and transaction_id is not null and transaction_id<>'' then fund_merchant_no else null end fund_merchant_no from payment where order_no=? "
                + "and deleted=0 and (biz_type='ORDER' or biz_type is null) "
                + "and standard_status in ('PAID','REFUNDING','REFUNDED') order by id desc limit 2", String.class, orderNo);
        if (payments.size() > 1) return null;
        String paid = payments.isEmpty() ? null : payments.get(0);
        if (paid != null && !paid.isBlank() && !saved.isEmpty() && !saved.contains(paid)) return null;
        if (paid != null && !paid.isBlank()) return paid;
        // 历史明确提交过的请求可用其原商编，未知来源的未分账订单待核实。
        return payments.isEmpty() && saved.size() == 1 && items.stream().allMatch(item -> saved.contains(item.record().getDivideMerchantNo())
                && item.record().getDivideRequestId()!=null && !item.record().getDivideRequestId().isBlank())
                ? saved.iterator().next() : null;
    }

    /** 结果未知时仅查单，按原请求接收方、金额和明细号确认成功。 */
    public int reconcileProcessingDivides(int limit) {
        if (!yeepayEnabled) return 0;
        List<SettlementRecord> pending = settlementRecordMapper.selectList(new LambdaQueryWrapper<SettlementRecord>()
                .eq(SettlementRecord::getDivideStatus, SettlementRecord.DIVIDE_PROCESSING)
                .orderByAsc(SettlementRecord::getUpdateTime).orderByAsc(SettlementRecord::getId).last("limit " + Math.max(1, Math.min(limit, 500))));
        Set<String> visited = new HashSet<>();
        int confirmed = 0;
        for (SettlementRecord row : pending) {
            if (row.getDivideRequestId()==null || row.getDivideRequestId().isBlank() || row.getDivideMerchantNo()==null || row.getDivideMerchantNo().isBlank()
                    || row.getDivideRequestedAmount()==null || row.getDivideReceiverNo()==null) {
                transitionReview(row,false);
                continue;
            }
            if (!visited.add(row.getOrderId()+":"+row.getDivideRequestId())) continue;
            String orderNo = resolveOrderNo(row);
            if (orderNo == null) {transitionReview(row,false);continue;}
            try {
                Map<String,Object> result = SignedYeepayFundsClient.post(serverInternalRestClient,callbackSecret,"/internal/yeepay/divide/query",
                        Map.of("orderId", orderNo, "merchantNo", row.getDivideMerchantNo(),"divideRequestId", row.getDivideRequestId()));
                if (result == null || !Boolean.TRUE.equals(result.get("supported"))) continue;
                List<SettlementRecord> batch = settlementRecordMapper.selectList(new LambdaQueryWrapper<SettlementRecord>()
                        .eq(SettlementRecord::getOrderId, row.getOrderId())
                        .eq(SettlementRecord::getDivideRequestId, row.getDivideRequestId()));
                if (!completeBatchProof(result,expectedReceivers(batch,aggregatedRequest(row.getDivideRequestId()),row.getDivideMerchantNo()),String.valueOf(result.get("status")))) continue;
                for (SettlementRecord record : batch) {
                    if (!SettlementRecord.DIVIDE_PROCESSING.equals(record.getDivideStatus())
                            || !row.getDivideMerchantNo().equals(record.getDivideMerchantNo())
                            || record.getDivideReceiverNo() == null || record.getDivideRequestedAmount() == null) continue;
                    if ("SUCCESS".equals(result.get("status"))) {
                        boolean aggregate=aggregatedRequest(row.getDivideRequestId());
                        Long expected=expectedReceiverAmount(batch,record,aggregate);
                        if (expected==null) continue;
                        String detailNo = matchedDetail(result, record.getDivideReceiverNo(), expected);
                        long sameReceiver = batch.stream().filter(r -> java.util.Objects.equals(r.getDivideReceiverNo(),record.getDivideReceiverNo())
                                && java.util.Objects.equals(r.getDivideRequestedAmount(),record.getDivideRequestedAmount())).count();
                        if (detailNo != null && (aggregate || sameReceiver==1) && confirmDivide(record,row.getDivideRequestId(),
                                record.getDivideRequestedAmount(),detailNo,result)) confirmed++;
                    } else if ("FAIL".equals(result.get("status")) && matchedFailure(result,record.getDivideReceiverNo(),expectedReceiverAmount(batch,record,aggregatedRequest(row.getDivideRequestId())))) {
                        markDivideFailed(record, row.getDivideRequestId());
                    }
                }
            } catch (Exception e) {
                log.warn("分账查单未确认 requestId={} err={}",row.getDivideRequestId(),e.getMessage());
            } finally {
                // 未核证的旧请求排到队尾，后续订单也能获得查单机会。
                paymentChannelJdbcTemplate.update("update settlement_record set update_time=current_timestamp where order_id=? and divide_request_id=? and divide_status='PROCESSING'",row.getOrderId(),row.getDivideRequestId());
            }
        }
        return confirmed;
    }

    /** 已确认直付分账按原商编和原请求号低频复核。反转仅冻结既有凭证，绝不补发。 */
    public int reconcileConfirmedDivides(int limit) {
        if (!yeepayEnabled) return 0;
        LocalDateTime cutoff=LocalDateTime.now().minusHours(24);
        List<SettlementRecord> due=settlementRecordMapper.selectList(new LambdaQueryWrapper<SettlementRecord>()
                .in(SettlementRecord::getDivideStatus,List.of(SettlementRecord.DIVIDE_SUCCESS,"REVIEW"))
                .gt(SettlementRecord::getAmount,0L)
                .in(SettlementRecord::getStatus,List.of(LedgerServiceConstants.SETTLED,LedgerServiceConstants.SETTLEABLE))
                .le(SettlementRecord::getUpdateTime,cutoff)
                .orderByAsc(SettlementRecord::getUpdateTime).orderByAsc(SettlementRecord::getId)
                .last("limit "+Math.max(1,Math.min(limit,500))));
        Set<String> visited=new HashSet<>();
        int reviewed=0;
        for(SettlementRecord row:due) {
            if (row.getDivideRequestId()==null || row.getDivideRequestId().isBlank() || row.getDivideMerchantNo()==null || row.getDivideMerchantNo().isBlank()
                    || row.getDivideRequestedAmount()==null || row.getDivideReceiverNo()==null || row.getYeepayDivideDetailNo()==null) {
                reviewed+=transitionReview(row,false);
                paymentChannelJdbcTemplate.update("update settlement_record set update_time=current_timestamp where id=? and divide_status='REVIEW'",row.getId());
                continue;
            }
            if (!visited.add(row.getOrderId()+":"+row.getDivideRequestId())) continue;
            // 同原请求的复查以持久更新时间 CAS 领取，多个调度实例不能同时拿历史快照互相覆盖。
            int claimed=paymentChannelJdbcTemplate.update("update settlement_record set update_time=current_timestamp where order_id=? and divide_request_id=? and divide_status in ('SUCCESS','REVIEW') and update_time<=?",row.getOrderId(),row.getDivideRequestId(),cutoff);
            if (claimed<=0) continue;
            String orderNo=resolveOrderNo(row);
            if (orderNo==null) {
                reviewed+=transitionReview(row,false);
                paymentChannelJdbcTemplate.update("update settlement_record set update_time=current_timestamp where id=? and divide_status='REVIEW'",row.getId());
                continue;
            }
            try {
                Map<String,Object> result=SignedYeepayFundsClient.post(serverInternalRestClient,callbackSecret,"/internal/yeepay/divide/query",
                        Map.of("orderId",orderNo,"merchantNo",row.getDivideMerchantNo(),"divideRequestId",row.getDivideRequestId()));
                if (result==null || !Boolean.TRUE.equals(result.get("supported"))) continue;
                String status=String.valueOf(result.get("status"));
                if (!List.of("SUCCESS","FAIL","NOT_FOUND").contains(status)) continue;
                List<SettlementRecord> batch=settlementRecordMapper.selectList(new LambdaQueryWrapper<SettlementRecord>()
                        .eq(SettlementRecord::getOrderId,row.getOrderId()).eq(SettlementRecord::getDivideRequestId,row.getDivideRequestId()));
                boolean validBatch=completeBatchProof(result,expectedReceivers(batch,aggregatedRequest(row.getDivideRequestId()),row.getDivideMerchantNo()),status);
                for(SettlementRecord record:batch) {
                    if (!List.of(SettlementRecord.DIVIDE_SUCCESS,"REVIEW").contains(record.getDivideStatus()) || record.getAmount()==null || record.getAmount()<=0L
                            || !row.getDivideMerchantNo().equals(record.getDivideMerchantNo())) continue;
                    boolean aggregate=aggregatedRequest(row.getDivideRequestId());
                    Long expected=expectedReceiverAmount(batch,record,aggregate);
                    long duplicates=batch.stream().filter(r->java.util.Objects.equals(r.getDivideReceiverNo(),record.getDivideReceiverNo())
                            && java.util.Objects.equals(r.getDivideRequestedAmount(),record.getDivideRequestedAmount())).count();
                    String detail=validBatch && "SUCCESS".equals(status) && expected!=null && record.getDivideReceiverNo()!=null && (aggregate || duplicates==1)
                            ? matchedDetail(result,record.getDivideReceiverNo(),expected):null;
                    boolean matched=detail!=null && detail.equals(record.getYeepayDivideDetailNo()) && record.getDivideRequestedAmount()!=null
                            && record.getDivideRequestedAmount().equals(record.getDividedAmount())
                            && (record.getUniqueDivideNo()==null || !(result.get("uniqueDivideNo") instanceof String no) || record.getUniqueDivideNo().equals(no));
                    if (!matched || "REVIEW".equals(record.getDivideStatus())) reviewed+=transitionReview(record,matched);
                }
            } catch(Exception e) {
                log.warn("直付历史分账查证待处理 requestId={}",row.getDivideRequestId(),e);
            } finally {
                paymentChannelJdbcTemplate.update("update settlement_record set update_time=current_timestamp where order_id=? and divide_request_id=? and divide_status in ('SUCCESS','REVIEW')",row.getOrderId(),row.getDivideRequestId());
            }
        }
        return reviewed;
    }

    private int transitionReview(SettlementRecord record,boolean matched) {
        String next=matched?SettlementRecord.DIVIDE_SUCCESS:"REVIEW";
        if(next.equals(record.getDivideStatus())) return 0;
        SettlementRecord patch=new SettlementRecord();patch.setDivideStatus(next);
        // 保留原分账请求、商编、金额、明细及渠道流水。查询状态与本地领取状态 CAS，不能覆盖新业务变更。
        return settlementRecordMapper.update(patch,new LambdaUpdateWrapper<SettlementRecord>()
                .eq(SettlementRecord::getId,record.getId()).eq(SettlementRecord::getDivideStatus,record.getDivideStatus())
                .eq(record.getDivideRequestId()!=null,SettlementRecord::getDivideRequestId,record.getDivideRequestId())
                .isNull(record.getDivideRequestId()==null,SettlementRecord::getDivideRequestId));
    }

    private Long expectedReceiverAmount(List<SettlementRecord> batch, SettlementRecord record,boolean aggregate) {
        if (!aggregate) return record.getDivideRequestedAmount();
        long amount=0L;
        for(SettlementRecord item:batch) {
            if (!java.util.Objects.equals(record.getDivideReceiverNo(),item.getDivideReceiverNo())) continue;
            if (item.getDivideRequestedAmount()==null || !java.util.Objects.equals(record.getDivideMerchantNo(),item.getDivideMerchantNo())) return null;
            amount=Math.addExact(amount,item.getDivideRequestedAmount());
        }
        return amount;
    }

    private record ReceiverAmount(String receiver,long amount) { }

    private List<ReceiverAmount> expectedReceivers(List<SettlementRecord> batch,boolean aggregate,String merchant) {
        List<ReceiverAmount> expected=new ArrayList<>();
        Map<String,Long> totals=new LinkedHashMap<>();
        for(SettlementRecord record:batch) {
            if (!merchant.equals(record.getDivideMerchantNo()) || record.getDivideReceiverNo()==null || record.getDivideReceiverNo().isBlank()
                    || record.getDivideRequestedAmount()==null || record.getDivideRequestedAmount()<=0L) return List.of();
            if (aggregate) totals.merge(record.getDivideReceiverNo(),record.getDivideRequestedAmount(),Math::addExact);
            else expected.add(new ReceiverAmount(record.getDivideReceiverNo(),record.getDivideRequestedAmount()));
        }
        if (aggregate) totals.forEach((receiver,amount)->expected.add(new ReceiverAmount(receiver,amount)));
        return expected;
    }

    /** 按完整原请求比对明细多重集合及第三方唯一流水，不能只匹配其中一条就释放资金。 */
    private boolean completeBatchProof(Map<String,Object> result,List<ReceiverAmount> expected,String status) {
        if (expected.isEmpty() || !List.of("SUCCESS","FAIL").contains(status)
                || !(result.get("details") instanceof List<?> details) || details.size()!=expected.size()) return false;
        Map<ReceiverAmount,Integer> remaining=new HashMap<>();
        for(ReceiverAmount e:expected) remaining.merge(e,1,Integer::sum);
        Set<String> uniqueDetails=new HashSet<>();
        for(Object value:details) {
            if (!(value instanceof Map<?,?> detail) || !status.equals(detail.get("status")) || !(detail.get("ledgerNo") instanceof String receiver)) return false;
            Long amount;
            try { amount=new java.math.BigDecimal(detail.get("amount").toString()).movePointRight(2).longValueExact(); }
            catch (RuntimeException e) { return false; }
            ReceiverAmount item=new ReceiverAmount(receiver,amount);
            Integer count=remaining.get(item);
            if (count==null || count<=0) return false;
            remaining.put(item,count-1);
            if ("SUCCESS".equals(status) && (!(detail.get("divideDetailNo") instanceof String no) || no.isBlank() || !uniqueDetails.add(no))) return false;
        }
        return remaining.values().stream().allMatch(n->n==0);
    }

    private boolean matchedFailure(Map<String,Object> result,String receiver,Long amount) {
        if (amount==null || !(result.get("details") instanceof List<?> details)) return false;
        int matched=0;
        for(Object raw:details) {
            if (!(raw instanceof Map<?,?> detail) || !receiver.equals(detail.get("ledgerNo"))) continue;
            try {
                if (detail.get("amount")==null || new java.math.BigDecimal(detail.get("amount").toString()).movePointRight(2).longValueExact()!=amount) continue;
            } catch (ArithmeticException | NumberFormatException ex) { continue; }
            if (!"FAIL".equals(detail.get("status"))) return false;
            matched++;
        }
        return matched==1;
    }

    private String matchedDetail(Map<String,Object> result, String receiverNo, long amount) {
        if (!(result.get("details") instanceof List<?> details)) return null;
        String matched = null;
        for (Object raw : details) {
            if (!(raw instanceof Map<?,?> detail) || !receiverNo.equals(detail.get("ledgerNo"))) continue;
            if (!"SUCCESS".equals(detail.get("status")) || detail.get("amount") == null) continue;
            try {
                if (new java.math.BigDecimal(detail.get("amount").toString()).movePointRight(2).longValueExact() != amount) continue;
            } catch (ArithmeticException | NumberFormatException ex) { continue; }
            if (matched != null || !(detail.get("divideDetailNo") instanceof String no) || no.isBlank()) return null;
            matched = no;
        }
        return matched;
    }

    private boolean confirmDivide(SettlementRecord record,String requestId,long amount,String detailNo,Map<String,Object> result) {
        SettlementRecord patch = new SettlementRecord();
        patch.setDivideStatus(SettlementRecord.DIVIDE_SUCCESS);
        patch.setDividedAmount(amount);
        patch.setDivideTime(LocalDateTime.now());
        patch.setYeepayDivideDetailNo(detailNo);
        if (result.get("uniqueDivideNo") instanceof String uniqueNo && !uniqueNo.isBlank()) patch.setUniqueDivideNo(uniqueNo);
        return settlementRecordMapper.update(patch, new LambdaUpdateWrapper<SettlementRecord>()
                .eq(SettlementRecord::getId,record.getId()).eq(SettlementRecord::getDivideStatus,SettlementRecord.DIVIDE_PROCESSING)
                .eq(SettlementRecord::getDivideRequestId,requestId)) == 1;
    }

    /** 只有「未分过且不在售后期冻结中」的记录可以发起分账。 */
    private boolean isDivisible(SettlementRecord record) {
        String status = record.getDivideStatus();
        // HOLD 需单独判断：仍在冻结期的不能分，到期的可以
        if (SettlementRecord.DIVIDE_HOLD.equals(status)) {
            return !isHoldActive(record);
        }
        return status == null
                || SettlementRecord.DIVIDE_NONE.equals(status)
                || SettlementRecord.DIVIDE_FAIL.equals(status)
                || SettlementRecord.DIVIDE_PENDING_ONBOARD.equals(status)
                || SettlementRecord.DIVIDE_PENDING_CLEARING.equals(status);
    }

    /**
     * 标记待清算。
     *
     * <p>这不是终态：清算通知到达后会转回可分割状态，由
     * {@code divideForOrder} 或 {@code DivideRetryJob} 重新处理。
     */
    private void markPendingClearing(SettlementRecord record) {
        if (SettlementRecord.DIVIDE_PENDING_CLEARING.equals(record.getDivideStatus())) {
            return;
        }
        SettlementRecord patch = new SettlementRecord();
        patch.setId(record.getId());
        patch.setDivideStatus(SettlementRecord.DIVIDE_PENDING_CLEARING);
        if (transitionUnsent(record, patch)) record.setDivideStatus(SettlementRecord.DIVIDE_PENDING_CLEARING);
    }

    private void markPendingOnboard(SettlementRecord record) {
        if (SettlementRecord.DIVIDE_PENDING_ONBOARD.equals(record.getDivideStatus())) {
            return;
        }
        SettlementRecord patch = new SettlementRecord();
        patch.setId(record.getId());
        patch.setDivideStatus(SettlementRecord.DIVIDE_PENDING_ONBOARD);
        if (transitionUnsent(record, patch)) record.setDivideStatus(SettlementRecord.DIVIDE_PENDING_ONBOARD);
    }

    /**
     * 标记售后期冻结。
     *
     * <p>已处于 HOLD 且到期时间未变时跳过，避免重复更新。
     */
    private void markHold(SettlementRecord record, LocalDateTime holdUntil) {
        if (SettlementRecord.DIVIDE_HOLD.equals(record.getDivideStatus())
                && record.getDivideHoldUntil() != null
                && record.getDivideHoldUntil().equals(holdUntil)) {
            return;
        }
        SettlementRecord patch = new SettlementRecord();
        patch.setId(record.getId());
        patch.setDivideStatus(SettlementRecord.DIVIDE_HOLD);
        patch.setDivideHoldUntil(holdUntil);
        if (transitionUnsent(record, patch)) {
            record.setDivideStatus(SettlementRecord.DIVIDE_HOLD);
            record.setDivideHoldUntil(holdUntil);
        }
    }

    private boolean transitionUnsent(SettlementRecord record, SettlementRecord patch) {
        if (!isDivisible(record) || !isSettled(record)) return false;
        LambdaUpdateWrapper<SettlementRecord> condition = new LambdaUpdateWrapper<SettlementRecord>()
                .eq(SettlementRecord::getId, record.getId())
                .eq(SettlementRecord::getStatus, record.getStatus());
        if (record.getDivideStatus() == null) condition.isNull(SettlementRecord::getDivideStatus);
        else condition.eq(SettlementRecord::getDivideStatus, record.getDivideStatus());
        return settlementRecordMapper.update(patch, condition) == 1;
    }

    /** 该记录是否仍处于售后期冻结中。 */
    private boolean isHoldActive(SettlementRecord record) {
        if (!SettlementRecord.DIVIDE_HOLD.equals(record.getDivideStatus())) {
            return false;
        }
        return record.getDivideHoldUntil() != null
                && record.getDivideHoldUntil().isAfter(LocalDateTime.now());
    }

    private void markDivideFailed(SettlementRecord record, String requestId) {
        SettlementRecord patch = new SettlementRecord();
        patch.setDivideStatus(SettlementRecord.DIVIDE_FAIL);
        settlementRecordMapper.update(patch, new LambdaUpdateWrapper<SettlementRecord>()
                .eq(SettlementRecord::getId, record.getId())
                .eq(SettlementRecord::getDivideStatus, SettlementRecord.DIVIDE_PROCESSING)
                .eq(SettlementRecord::getDivideRequestId, requestId));
    }

    /**
     * 解析主体对应的易宝分账接收方编号（{@code ledgerNo}）。
     *
     * <p><b>平台主体的特殊处理</b>：平台自己就是「平台商」本身，
     * 不需要（也不可能有）入驻记录。它的 {@code ledgerNo} 直接取
     * {@code platform_profile.pay_config} 里的 {@code yeepayPlatformMerchantNo}
     * （见 {@link com.wuling.finance.yeepay.YeepayConfigReader}）。
     *
     * <p>这样做的业务意义：平台份额能与已入驻经营者的份额在同一批
     * {@code divide/apply} 里一起分走，<b>不必等所有经营者都入驻</b>。
     * 否则订单会长期卡在「部分分账」，平台自己的现金流被冻结。
     *
     * <p>按每条记录自己的 {@code subjectId} 查询，避免多主体同订单时串号。
     */
    private String receiverMerchantNo(SettlementRecord record) {
        if (record == null || record.getSubjectId() == null) {
            return null;
        }
        // 平台主体：直接用平台商商编（已确认易宝允许 merchantNo == ledgerNo）
        if (isPlatformSubject(record.getSubjectId())) {
            String platformNo = yeepayConfigReader.platformMerchantNo();
            if (platformNo == null) {
                log.warn("平台商商编未配置，平台份额无法分账 subjectId={}", record.getSubjectId());
                return null;
            }
            return platformNo;
        }
        String merchantNo = onboardService.yeepayMerchantNo(record.getSubjectId());
        return merchantNo == null || merchantNo.isBlank() ? null : merchantNo;
    }

    /** 该主体是否为平台主体。 */
    private boolean isPlatformSubject(Long subjectId) {
        if (subjectId == null) {
            return false;
        }
        try {
            Long platformId = subjectQueryPort.findFirstByType("PLATFORM");
            return platformId != null && platformId.equals(subjectId);
        } catch (Exception e) {
            log.warn("查询平台主体失败 subjectId={} err={}", subjectId, e.getMessage());
            return false;
        }
    }

    /**
     * 解析订单号：优先用结算记录上的冗余列，为空时回退查一次快照。
     *
     * <p><b>为什么需要回退</b>：{@code order_no} 列是 V113 才加的，
     * 早期数据靠迁移按 order_id 回填；若某条记录既没回填成功、
     * 又是在补写逻辑上线前产生的，就会出现 orderNo 为空。
     * 此时代码若不回退，这笔钱将永远无法分账。
     *
     * <p>回退是低频路径（正常情况 orderNo 一定有值），
     * 因此只在必要时查一次，不引入额外开销。
     */
    private String resolveOrderNo(SettlementRecord record) {
        if (record == null) {
            return null;
        }
        if (record.getOrderNo() != null && !record.getOrderNo().isBlank()) {
            return record.getOrderNo();
        }
        if (record.getSnapshotId() == null || splitSnapshotMapper == null) {
            return null;
        }
        try {
            com.wuling.finance.entity.SplitSnapshot snapshot =
                    splitSnapshotMapper.selectById(record.getSnapshotId());
            if (snapshot != null && snapshot.getOrderNo() != null) {
                // 顺手补回冗余列，避免每次补分账都再查一次快照
                SettlementRecord patch = new SettlementRecord();
                patch.setId(record.getId());
                patch.setOrderNo(snapshot.getOrderNo());
                settlementRecordMapper.updateById(patch);
                record.setOrderNo(snapshot.getOrderNo());
                return snapshot.getOrderNo();
            }
        } catch (Exception e) {
            log.warn("回退查询订单号失败 recordId={} snapshotId={} err={}",
                    record.getId(), record.getSnapshotId(), e.getMessage());
        }
        return null;
    }

    private record DivideItem(SettlementRecord record, String merchantNo) {
    }

    /**
     * 结算状态常量。
     *
     * <p>放在这里而不是引用 {@code LedgerService}，是为了避免 finance.divide
     * 对 finance.service 的反向依赖成环。
     */
    private static final class LedgerServiceConstants {
        static final String SETTLED = "SETTLED";
        static final String SETTLEABLE = "SETTLEABLE";
    }
}
