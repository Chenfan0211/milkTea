package com.wuling.marketing.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wuling.common.api.PageResult;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.marketing.dto.StoredValuePackageDTO;
import com.wuling.marketing.dto.StoredValueRecordDTO;
import com.wuling.marketing.entity.Coupon;
import com.wuling.marketing.entity.StoredValueOrder;
import com.wuling.marketing.entity.StoredValuePackage;
import com.wuling.marketing.entity.StoredValuePackageCoupon;
import com.wuling.marketing.entity.StoredValueTxn;
import com.wuling.marketing.mapper.CouponMapper;
import com.wuling.marketing.mapper.StoredValueOrderMapper;
import com.wuling.marketing.mapper.StoredValuePackageCouponMapper;
import com.wuling.marketing.mapper.StoredValuePackageMapper;
import com.wuling.marketing.mapper.StoredValueTxnMapper;
import com.wuling.marketing.subscribe.MarketingSubscribeNotifier;
import com.wuling.user.entity.AppUser;
import com.wuling.user.mapper.AppUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 储值充值。
 *
 * <p>对齐方案：储值购买时不分账，核销消费时才分账（预收资金不提前分配）。
 *
 * <p><b>支付生命周期（第 15 期改造）</b>：
 * 原实现 {@code recharge()} 一次性完成「建单 + 直接置 PAID + 入账」，
 * 那是 mock 时代的一步到位写法。接入微信支付后必须拆开：
 * <ol>
 *   <li>{@link #createOrder} —— 建单（UNPAID），返回订单号供支付渠道下单；</li>
 *   <li>{@link #markPaid} —— 由<b>支付回调</b>调用，幂等地置 PAID 并入账。</li>
 * </ol>
 * 关键：入账只能由回调触发，绝不能由前端 {@code requestPayment} 的成功回调触发 ——
 * 前端回调不代表资金到账。
 *
 * <p><b>幂等</b>：{@link #markPaid} 以「UNPAID → PAID」的条件更新作为闸门，
 * 微信重复回调不会重复入账。
 */
@Service
public class StoredValueService {

    private static final Logger log = LoggerFactory.getLogger(StoredValueService.class);

    private static final DateTimeFormatter NO_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    /** 支付状态：待支付 */
    public static final String PAY_UNPAID = "UNPAID";
    /** 支付状态：已支付 */
    public static final String PAY_PAID = "PAID";
    /** 支付状态：已取消（用户主动取消未支付订单） */
    public static final String PAY_CANCELED = "CANCELED";

    /** 储值订单支付时限（分钟）：与小程序端 orders.js PAYMENT_WINDOW_MINUTES 保持一致。 */
    public static final long PAYMENT_WINDOW_MINUTES = 15;

    private final StoredValuePackageMapper packageMapper;
    private final StoredValuePackageCouponMapper packageCouponMapper;
    private final StoredValueOrderMapper orderMapper;
    private final CouponMapper couponMapper;
    private final AppUserMapper appUserMapper;
    private final StoredValueTxnMapper storedValueTxnMapper;
    @Autowired
    private StoredValueFundingService fundingService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired(required = false)
    private MarketingSubscribeNotifier subscribeNotifier;

    @Autowired(required = false)
    private StoredValueGiftCouponService giftCouponService;

    /**
     * 读全局储值使用说明（app_config.stored_value_usage）。
     * 用字段注入而非构造参数：本类既有单测用 5/6 参数构造直接 new，
     * 改构造签名会破坏单测；字段为 null 时回落空列表，不影响既有行为。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    /** 兼容既有单测与旧调用。 */
    public StoredValueService(StoredValuePackageMapper packageMapper,
                              StoredValuePackageCouponMapper packageCouponMapper,
                              StoredValueOrderMapper orderMapper,
                              CouponMapper couponMapper,
                              AppUserMapper appUserMapper) {
        this(packageMapper, packageCouponMapper, orderMapper, couponMapper, appUserMapper, null);
    }

    @Autowired
    public StoredValueService(StoredValuePackageMapper packageMapper,
                              StoredValuePackageCouponMapper packageCouponMapper,
                              StoredValueOrderMapper orderMapper,
                              CouponMapper couponMapper,
                              AppUserMapper appUserMapper,
                              StoredValueTxnMapper storedValueTxnMapper) {
        this.packageMapper = packageMapper;
        this.packageCouponMapper = packageCouponMapper;
        this.orderMapper = orderMapper;
        this.couponMapper = couponMapper;
        this.appUserMapper = appUserMapper;
        this.storedValueTxnMapper = storedValueTxnMapper;
    }

    // ============================================================
    // 套餐查询
    // ============================================================

    /**
     * 启用中的储值套餐（含赠券与使用说明）。
     *
     * <p>返回 DTO 而非实体：赠券在关联表、说明在 JSON 列，两者都不在实体字段中，
     * 直接下发实体会让小程序端赠券区恒为空。
     */
    public List<StoredValuePackageDTO> listPackages() {
        List<StoredValuePackage> packages = packageMapper.selectList(
                new LambdaQueryWrapper<StoredValuePackage>()
                        .eq(StoredValuePackage::getStatus, "enabled")
                        .orderByAsc(StoredValuePackage::getAmount));
        List<StoredValuePackageDTO> result = new ArrayList<>(packages.size());
        for (StoredValuePackage pkg : packages) {
            result.add(toDTO(pkg));
        }
        return result;
    }

    /** 单个套餐（含赠券与说明）；不存在或未启用时抛业务异常 */
    public StoredValuePackageDTO requireEnabledPackage(Long packageId) {
        StoredValuePackage pkg = packageMapper.selectById(packageId);
        if (pkg == null || !"enabled".equals(pkg.getStatus())) {
            throw new BusinessException(ResultCode.NOT_FOUND, "储值套餐不存在或已下架");
        }
        return toDTO(pkg);
    }

    private StoredValuePackageDTO toDTO(StoredValuePackage pkg) {
        StoredValuePackageDTO dto = new StoredValuePackageDTO();
        dto.setId(pkg.getId());
        dto.setCode(pkg.getCode());
        dto.setName(pkg.getName());
        dto.setAmount(pkg.getAmount());
        dto.setStatus(pkg.getStatus());
        dto.setCoupons(loadGiftCoupons(pkg.getId()));
        // 使用说明改为全局共用（app_config.stored_value_usage），不再取每套餐的 usage_paragraphs
        dto.setUsageParagraphs(readGlobalUsage());
        return dto;
    }

    /** 赠券明细：关联表 JOIN coupon，解析出面额与展示文案 */
    private List<StoredValuePackageDTO.GiftCoupon> loadGiftCoupons(Long packageId) {
        List<StoredValuePackageCoupon> links = packageCouponMapper.selectList(
                new LambdaQueryWrapper<StoredValuePackageCoupon>()
                        .eq(StoredValuePackageCoupon::getPackageId, packageId));
        List<StoredValuePackageDTO.GiftCoupon> result = new ArrayList<>(links.size());
        for (StoredValuePackageCoupon link : links) {
            Coupon coupon = couponMapper.selectById(link.getCouponId());
            if (coupon == null) {
                // 券模板被删除时跳过该项，不影响整个套餐展示
                continue;
            }
            StoredValuePackageDTO.GiftCoupon item = new StoredValuePackageDTO.GiftCoupon();
            item.setCouponId(coupon.getId());
            item.setAmount(coupon.getAmount());
            item.setQuantity(link.getCount() == null ? 0 : link.getCount());
            item.setDescription(StringUtils.hasText(coupon.getName())
                    ? coupon.getName()
                    : "储值赠送券");
            result.add(item);
        }
        return result;
    }

    /** 读取全局储值使用说明（app_config.stored_value_usage）；缺失/异常返回空列表由前端回落默认 */
    private List<String> readGlobalUsage() {
        if (jdbcTemplate == null) {
            return List.of();
        }
        try {
            List<java.util.Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "select value from app_config where config_key = 'stored_value_usage' and deleted = 0");
            if (rows.isEmpty() || rows.get(0).get("value") == null) {
                return List.of();
            }
            return objectMapper.readValue(String.valueOf(rows.get(0).get("value")),
                    new TypeReference<List<String>>() {
                    });
        } catch (Exception e) {
            log.warn("全局储值使用说明读取失败，按空处理: {}", e.getMessage());
            return List.of();
        }
    }

    /** JSON 字符串数组 -> List；解析失败返回空列表，由前端回落默认文案 */
    private List<String> parseParagraphs(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            log.warn("储值套餐使用说明解析失败，按空处理: {}", e.getMessage());
            return List.of();
        }
    }

    // ============================================================
    // 充值：建单 / 入账
    // ============================================================

    /**
     * 创建储值订单（UNPAID），不改变余额。
     *
     * <p>金额以<b>服务端套餐配置</b>为准，不接受前端传入 —— 否则可被篡改金额。
     *
     * @param userId    当前登录用户
     * @param packageId 套餐 ID
     * @return 待支付的储值订单
     */
    public StoredValueOrder createOrder(Long userId, Long packageId) {
        return createOrder(userId, packageId, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public StoredValueOrder createOrder(Long userId, Long packageId, Long storeSubjectId) {
        StoredValuePackageDTO pkg = requireEnabledPackage(packageId);
        AppUser user = appUserMapper.selectById(userId);
        if (user == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "用户不存在");
        }

        StoredValueOrder order = new StoredValueOrder();
        order.setOrderNo(nextNo("CZ"));
        order.setUserId(userId);
        order.setPackageId(packageId);
        order.setStoreSubjectId(storeSubjectId);
        order.setAmount(pkg.getAmount());
        order.setPayStatus(PAY_UNPAID);
        orderMapper.insert(order);
        log.info("stored value order created orderNo={} userId={} amount={}",
                order.getOrderNo(), userId, pkg.getAmount());
        return order;
    }

    /** 按订单号查询储值订单；不存在时抛业务异常 */
    public StoredValueOrder requireByOrderNo(String orderNo) {
        StoredValueOrder order = orderMapper.selectOne(
                new LambdaQueryWrapper<StoredValueOrder>()
                        .eq(StoredValueOrder::getOrderNo, orderNo));
        if (order == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "储值订单不存在");
        }
        return order;
    }

    /**
     * 取消未支付储值订单（用户主动）。
     *
     * <p>只允许取消 UNPAID 订单；已支付订单不允许取消，已取消订单幂等返回。
     * 以「pay_status = UNPAID」为条件做原子更新，避免并发重复取消。
     *
     * @param userId  当前登录用户
     * @param orderNo 储值订单号
     * @return 取消后的订单
     */
    @Transactional(rollbackFor = Exception.class)
    public StoredValueOrder cancelOrder(Long userId, String orderNo) {
        StoredValueOrder order = requireByOrderNo(orderNo);
        if (!order.getUserId().equals(userId)) {
            throw new BusinessException(ResultCode.NOT_FOUND, "储值订单不存在");
        }
        if (PAY_CANCELED.equalsIgnoreCase(order.getPayStatus())) {
            return withDerivedStatus(order);
        }
        if (PAY_PAID.equalsIgnoreCase(order.getPayStatus())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "已支付订单不能取消");
        }

        StoredValueOrder patch = new StoredValueOrder();
        patch.setId(order.getId());
        patch.setPayStatus(PAY_CANCELED);
        int affected = orderMapper.update(patch,
                new LambdaQueryWrapper<StoredValueOrder>()
                        .eq(StoredValueOrder::getId, order.getId())
                        .eq(StoredValueOrder::getPayStatus, PAY_UNPAID));
        if (affected == 0) {
            // 已被并发处理过：重查返回最新状态
            return withDerivedStatus(requireByOrderNo(orderNo));
        }
        // 更新成功：直接基于内存对象标记取消状态并返回，避免额外重查
        order.setPayStatus(PAY_CANCELED);
        return withDerivedStatus(order);
    }

    /**
     * 标记订单已支付并给用户入账（由支付回调调用）。
     *
     * <p><b>幂等闸门</b>：以「pay_status = UNPAID」为条件做原子更新。
     * 更新影响 0 行说明已被处理过，直接返回，不再入账 ——
     * 微信回调会重试，缺此闸门会导致重复充值。
     *
     * <p><b>金额校验</b>：回调金额必须与订单金额一致，否则拒绝入账。
     * 不一致意味着回调可能被伪造或串单，入账即造成资金损失。
     *
     * @param orderNo       储值订单号
     * @param transactionId 微信支付交易号（mock 通道传渠道标识）
     * @param payerOpenid   支付者 openid（退款原路退回必需），可为 null
     * @param callbackAmount 回调金额（分）；为 null 时跳过金额校验（mock 路径已自行校验）
     * @return 入账后的订单；已被处理过时返回当前订单
     */
    @Transactional(rollbackFor = Exception.class)
    public StoredValueOrder markPaid(String orderNo, String transactionId,
                                     String payerOpenid, Long callbackAmount) {
        return markPaid(orderNo, transactionId, payerOpenid, callbackAmount, null, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public StoredValueOrder markPaid(String orderNo, String transactionId,
                                     String payerOpenid, Long callbackAmount, String channel, String merchantNo) {
        StoredValueOrder order = orderMapper.selectOne(new LambdaQueryWrapper<StoredValueOrder>()
                .eq(StoredValueOrder::getOrderNo,orderNo).last("for update"));
        if(order==null)throw new BusinessException(ResultCode.NOT_FOUND,"储值订单不存在");
        boolean real="WXPAY".equals(channel) || "YEEPAY".equals(channel);
        if(real && (!StringUtils.hasText(transactionId) || !StringUtils.hasText(merchantNo) || callbackAmount==null || fundingService==null)){
            throw new BusinessException(ResultCode.BAD_REQUEST,"储值充值原渠道资金凭证缺失");
        }

        if (callbackAmount != null && !order.getAmount().equals(callbackAmount)) {
            String detail = "储值订单金额=" + order.getAmount() + " 回调金额=" + callbackAmount
                    + " 微信交易号=" + transactionId;
            log.error("储值回调金额不一致，拒绝入账 orderNo={} {}", orderNo, detail);
            throw new BusinessException(ResultCode.BAD_REQUEST, "回调金额与订单金额不一致");
        }

        if (PAY_PAID.equals(order.getPayStatus())) {
            if (!java.util.Objects.equals(order.getTransactionId(),transactionId) || real && !fundingService.matchesRecharge(
                    order.getUserId(),orderNo,order.getAmount(),transactionId,channel,merchantNo)) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "储值订单原支付资金凭证不一致");
            }
            log.info("duplicate stored value callback ignored, orderNo={}", orderNo);
            return order;
        }

        // 正常未付单和已取消但确有渠道成功支付事实的迟到回调，都使用同一原子入账闸门。
        boolean verified = real
                && StringUtils.hasText(transactionId) && order.getAmount().equals(callbackAmount);
        StoredValueOrder update = new StoredValueOrder();
        update.setId(order.getId());
        update.setPayStatus(PAY_PAID);
        update.setTransactionId(transactionId);
        update.setPayerOpenid(payerOpenid);
        int affected = orderMapper.update(update,
                new LambdaQueryWrapper<StoredValueOrder>()
                        .eq(StoredValueOrder::getId, order.getId())
                        .in(StoredValueOrder::getPayStatus, verified ? List.of(PAY_UNPAID, PAY_CANCELED) : List.of(PAY_UNPAID)));
        if (affected == 0) {
            log.info("stored value order already settled, skip orderNo={}", orderNo);
            StoredValueOrder current = requireByOrderNo(orderNo);
            if (!PAY_PAID.equals(current.getPayStatus()) || (StringUtils.hasText(current.getTransactionId())
                    && !current.getTransactionId().equals(transactionId))) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "储值订单未确认入账，请核查原支付");
            }
            return current;
        }

        // 原子入账，避免「读-改-写」丢失更新
        if (appUserMapper.addBalance(order.getUserId(), order.getAmount()) != 1) {
            throw new IllegalStateException("储值充值账户入账失败");
        }
        if (fundingService != null) {
            fundingService.recordRecharge(order.getUserId(), orderNo, order.getAmount(), transactionId, verified ? channel : null, merchantNo);
        }
        StoredValueOrder paid = requireByOrderNo(orderNo);
        if (subscribeNotifier != null) {
            subscribeNotifier.notifyStoredValueRecharge(
                    order.getUserId(),
                    order.getStoreSubjectId(),
                    order.getAmount(),
                    paid.getUpdateTime() == null ? LocalDateTime.now() : paid.getUpdateTime(),
                    orderNo);
        }
        if (giftCouponService != null) {
            try {
                giftCouponService.issue(order.getUserId(), order.getPackageId(), orderNo);
            } catch (Exception e) {
                log.warn("储值赠券发放失败但不阻断充值 orderNo={} err={}", orderNo, e.getMessage());
            }
        }
        log.info("stored value recharge ok orderNo={} userId={} amount={}",
                orderNo, order.getUserId(), order.getAmount());
        return paid;
    }

    /**
     * 储值余额支付：从余额扣款，用于「点单订单」的支付。
     *
     * <p><b>为什么必须走服务端扣款</b>：前端曾用本地存储直接改余额
     * （{@code submitWithStoredValue} 只改本地 profile），既不产生支付记录，
     * 也无法防并发超扣。扣款是一次资金动作，必须在服务端以 DB 行为准。
     *
     * <p><b>并发与透支防护</b>：{@link AppUserMapper#addBalance} 的 SQL 条件带
     * {@code balance + delta >= 0}，扣到不足时返回 0 —— 这里据此抛「余额不足」，
     * 而不是当成系统错误。调用方（trade）在一个事务内完成
     * 「扣余额 + 置订单已支付 + 写支付单」，任一步失败整体回滚。
     *
     * @param userId  用户 ID
     * @param amount  扣款金额（分），必须 &gt; 0
     * @param bizNo   业务单号（点单订单号），仅用于日志与对账追溯
     * @throws BusinessException 余额不足 / 参数非法 / 用户不存在
     */
    /**
     * 储值余额支付：从余额扣款。
     *
     * <p>V55 的 stored_value_txn 以 bizNo 唯一记录资金动作；余额更新和
     * txn 状态在同一营销本地事务中提交，重复或并发请求只允许扣款一次。
     */
    @Transactional(rollbackFor = Exception.class, noRollbackFor = BusinessException.class)
    public void payWithBalance(Long userId, long amount, String bizNo) {
        payWithBalance(userId,amount,bizNo,1L);
    }

    @Transactional(rollbackFor=Exception.class,noRollbackFor=BusinessException.class)
    public void payWithBalance(Long userId,long amount,String bizNo,long epoch) {
        if(epoch<1)throw new BusinessException(ResultCode.BAD_REQUEST,"支付尝试版本无效");
        executeBalanceOperation(userId, amount, bizNo, StoredValueTxn.PAY,epoch,
                -amount, "储值余额不足，请先充值");
    }

    /**
     * 储值余额退回（仅用于「余额支付的订单」退款/取消）。
     *
     * <p>不走微信或 Mock 网关；资金入账和 stored_value_txn 状态同事务。
     */
    @Transactional(rollbackFor = Exception.class)
    public void refundToBalance(Long userId, long amount, String bizNo) {
        if(bizNo!=null && bizNo.startsWith("COMP:")){
            String outcome=compensatePayAttempt(userId,amount,"PAY:"+bizNo.substring(5),1L);
            if(!"COMPENSATED".equals(outcome))throw new BusinessException(ResultCode.BAD_REQUEST,"原余额扣款不存在");
            return;
        }
        executeBalanceOperation(userId, amount, bizNo, StoredValueTxn.REFUND,1L,
                amount, "用户不存在，无法退回储值余额");
    }

    /** 只允许当前版本真实扣款作为订单已付款的证据，回冲过的 PAY 审计记录仍保留。 */
    @Transactional(rollbackFor=Exception.class)
    public boolean confirmPayAttempt(Long userId,long amount,String bizNo,long epoch) {
        if(!validPayAttempt(userId,amount,bizNo,epoch) || appUserMapper.lockBalanceUser(userId)==null)return false;
        StoredValueTxn txn=storedValueTxnMapper.selectByBizNoForUpdate(bizNo);
        return txn!=null && StoredValueTxn.PAY.equals(txn.getOperationType()) && StoredValueTxn.SUCCESS.equals(txn.getStatus())
                && userId.equals(txn.getUserId()) && Long.valueOf(amount).equals(txn.getAmount()) && epochOf(txn)==epoch && !isFenced(txn);
    }

    /** 在营销本地同一事务内关闭原尝试；成功扣款则原号 COMP 幂等退款并封存其 PAY。 */
    @Transactional(rollbackFor=Exception.class)
    public String compensatePayAttempt(Long userId,long amount,String payBizNo,long epoch) {
        if(!validPayAttempt(userId,amount,payBizNo,epoch) || appUserMapper.lockBalanceUser(userId)==null)
            throw new BusinessException(ResultCode.BAD_REQUEST,"原余额支付补偿参数或用户无效");
        StoredValueTxn pay=storedValueTxnMapper.selectByBizNoForUpdate(payBizNo);
        if(pay==null){
            StoredValueTxn tombstone=new StoredValueTxn();
            tombstone.setBizNo(payBizNo); tombstone.setOrderNo(auditOrderNo(payBizNo)); tombstone.setUserId(userId);
            tombstone.setOperationType(StoredValueTxn.PAY); tombstone.setAmount(amount); tombstone.setStatus(StoredValueTxn.FAILED);
            tombstone.setIntentEpoch(epoch); tombstone.setPayFenced(1); tombstone.setResultMessage("未扣款尝试已关闭");
            try{
                if(storedValueTxnMapper.insert(tombstone)!=1)throw new IllegalStateException("余额支付栅栏登记失败");
                return "NO_DEBIT";
            }catch(DuplicateKeyException duplicate){
                pay=storedValueTxnMapper.selectByBizNoForUpdate(payBizNo);
                if(pay==null)throw new IllegalStateException("余额支付栅栏登记冲突",duplicate);
            }
        }
        validateReplay(pay,userId,amount,StoredValueTxn.PAY,payBizNo);
        if(epochOf(pay)>epoch)throw new BusinessException(ResultCode.BAD_REQUEST,"过期的余额支付补偿请求");
        if(StoredValueTxn.FAILED.equals(pay.getStatus())){
            if(!isFenced(pay) || epochOf(pay)!=epoch){
                if(storedValueTxnMapper.fenceNoDebit(pay.getId(),epoch)!=1)throw new IllegalStateException("余额支付栅栏写入失败");
            }
            return "NO_DEBIT";
        }
        if(!StoredValueTxn.SUCCESS.equals(pay.getStatus()) || epochOf(pay)!=epoch)
            throw new BusinessException(ResultCode.BAD_REQUEST,"余额支付原尝试状态待核证");
        executeBalanceOperation(userId,amount,"COMP:"+payBizNo.substring(4),StoredValueTxn.REFUND,epoch,
                amount,"用户不存在，无法补偿储值余额");
        if(!isFenced(pay) && storedValueTxnMapper.fenceCompensated(pay.getId(),epoch)!=1)
            throw new IllegalStateException("余额支付回冲栅栏写入失败");
        return "COMPENSATED";
    }

    private boolean validPayAttempt(Long userId,long amount,String bizNo,long epoch){
        return userId!=null && amount>0 && epoch>0 && bizNo!=null && bizNo.startsWith("PAY:") && bizNo.length()>4;
    }

    private static long epochOf(StoredValueTxn txn){return txn.getIntentEpoch()==null?1L:txn.getIntentEpoch();}
    private static boolean isFenced(StoredValueTxn txn){return Integer.valueOf(1).equals(txn.getPayFenced());}

    /**
     * 查询业务号是否存在成功的扣款资金记录（悬挂单补偿前确认确实扣过款）。
     */
    public boolean hasSuccessfulPay(String bizNo) {
        StoredValueTxn txn = storedValueTxnMapper.selectByBizNoForUpdate(bizNo);
        return txn != null && StoredValueTxn.PAY.equals(txn.getOperationType())
                && StoredValueTxn.SUCCESS.equals(txn.getStatus());
    }

    private void executeBalanceOperation(Long userId,
                                         long amount,
                                         String bizNo,
                                         String operationType,
                                         long epoch,
                                         long delta,
                                         String failureMessage) {
        if (userId == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "用户不存在");
        }
        if (amount <= 0) {
            throw new BusinessException(ResultCode.BAD_REQUEST,
                    StoredValueTxn.PAY.equals(operationType) ? "扣款金额必须大于 0" : "退回金额必须大于 0");
        }
        if (!StringUtils.hasText(bizNo)) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "业务单号不能为空");
        }
        if (storedValueTxnMapper == null) {
            throw new IllegalStateException("储值资金幂等 Mapper 未注入");
        }

        // 所有同用户的资金行统一先锁余额主体，再锁幂等流水，避免补偿和正常退款的锁逆序。
        appUserMapper.lockBalanceUser(userId);

        StoredValueTxn txn = new StoredValueTxn();
        txn.setBizNo(bizNo);
        txn.setUserId(userId);
        txn.setOrderNo(auditOrderNo(bizNo));
        txn.setOperationType(operationType);
        txn.setAmount(amount);
        txn.setStatus(StoredValueTxn.PROCESSING);
        txn.setIntentEpoch(epoch);
        txn.setPayFenced(0);
        try {
            if (storedValueTxnMapper.insert(txn) != 1) {
                throw new IllegalStateException("储值资金操作登记失败 bizNo=" + bizNo);
            }
        } catch (DuplicateKeyException duplicate) {
            txn = storedValueTxnMapper.selectByBizNoForUpdate(bizNo);
            if (txn == null) {
                throw new IllegalStateException("储值资金操作登记冲突但记录不存在 bizNo=" + bizNo, duplicate);
            }
            validateReplay(txn, userId, amount, operationType, bizNo);
            boolean pay=StoredValueTxn.PAY.equals(operationType);
            if(pay && (epoch<epochOf(txn) || isFenced(txn) && epoch<=epochOf(txn)
                    || StoredValueTxn.SUCCESS.equals(txn.getStatus()) && (isFenced(txn) || epoch!=epochOf(txn)))) {
                throw new BusinessException(ResultCode.BAD_REQUEST,"该余额支付尝试已关闭或退回，请重新确认支付");
            }
            if (StoredValueTxn.SUCCESS.equals(txn.getStatus())) {
                log.info("储值资金操作重复成功请求直接返回 bizNo={} operation={}", bizNo, operationType);
                return;
            }
            if (StoredValueTxn.PROCESSING.equals(txn.getStatus())) {
                throw new BusinessException(ResultCode.BAD_REQUEST, "该资金操作正在处理中，请稍后重试");
            }
            if (!StoredValueTxn.FAILED.equals(txn.getStatus())) {
                throw new IllegalStateException("储值资金操作状态非法 bizNo=" + bizNo + " status=" + txn.getStatus());
            }
            int reopened;
            if(pay && isFenced(txn)){
                reopened=storedValueTxnMapper.reopenFencedPay(txn.getId(),epochOf(txn),epoch);
            }else{
                if(pay && epoch!=epochOf(txn))throw new BusinessException(ResultCode.BAD_REQUEST,"余额支付尝试版本未核证");
                reopened=storedValueTxnMapper.retryFailed(txn.getId());
            }
            if (reopened != 1) {
                throw new IllegalStateException("储值资金失败状态重试抢占失败 txnId=" + txn.getId());
            }
        }

        int affected = appUserMapper.addBalance(userId, delta);
        if (affected == 0) {
            if (storedValueTxnMapper.markFailed(txn.getId(), failureMessage) != 1) {
                throw new IllegalStateException("储值资金失败状态写入失败 txnId=" + txn.getId());
            }
            log.warn("储值资金操作失败 bizNo={} userId={} amount={} operation={}",
                    bizNo, userId, amount, operationType);
            throw new BusinessException(ResultCode.BAD_REQUEST, failureMessage);
        }
        if (fundingService != null) {
            if (StoredValueTxn.PAY.equals(operationType)) fundingService.recordPay(txn);
            else fundingService.recordRefund(txn);
        }
        if (storedValueTxnMapper.markSuccess(txn.getId()) != 1) {
            throw new IllegalStateException("储值资金成功状态写入失败 txnId=" + txn.getId());
        }
        log.info("储值资金操作成功 bizNo={} userId={} amount={} operation={}",
                bizNo, userId, amount, operationType);
    }

    private void validateReplay(StoredValueTxn txn,
                                Long userId,
                                long amount,
                                String operationType,
                                String bizNo) {
        boolean sameRequest = operationType.equals(txn.getOperationType())
                && userId.equals(txn.getUserId())
                && txn.getAmount() != null
                && txn.getAmount() == amount;
        if (!sameRequest) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "业务单号已被其他资金操作使用");
        }
    }

    private String auditOrderNo(String bizNo) {
        return bizNo.length() <= 64 ? bizNo : bizNo.substring(0, 64);
    }

    /**
     * 我的储值流水（分页，时间倒序）。
     *
     * <p>归并两个数据源：
     * <ol>
     *   <li>充值：{@code stored_value_order} 中 {@code pay_status=PAID} 的订单；</li>
     *   <li>消费 / 退款：{@code stored_value_txn} 中 {@code status=SUCCESS}
     *       的 PAY（余额支付）与 REFUND（余额退回）。</li>
     * </ol>
     * 归并后再按时间倒序排序、内存分页，保证「最近的数据在最上面」。
     *
     * @param userId  用户 ID
     * @param current 页码（从 1 开始）
     * @param size    每页条数
     */
    public PageResult<StoredValueRecordDTO> myRecords(Long userId, long current, long size) {
        List<StoredValueRecordDTO> all = new ArrayList<>();

        // 充值：仅统计已支付入账的储值订单
        List<StoredValueOrder> paidOrders = orderMapper.selectList(
                new LambdaQueryWrapper<StoredValueOrder>()
                        .eq(StoredValueOrder::getUserId, userId)
                        .eq(StoredValueOrder::getPayStatus, PAY_PAID));
        for (StoredValueOrder order : paidOrders) {
            StoredValueRecordDTO dto = new StoredValueRecordDTO();
            dto.setType("RECHARGE");
            dto.setTitle("储值充值");
            dto.setAmount(order.getAmount());
            dto.setBizNo(order.getOrderNo());
            dto.setTime(order.getCreateTime());
            all.add(dto);
        }

        // 消费 / 退款：仅统计成功的资金操作
        List<StoredValueTxn> txns = storedValueTxnMapper.selectList(
                new LambdaQueryWrapper<StoredValueTxn>()
                        .eq(StoredValueTxn::getUserId, userId)
                        .eq(StoredValueTxn::getStatus, StoredValueTxn.SUCCESS)
                        .in(StoredValueTxn::getOperationType,
                                StoredValueTxn.PAY, StoredValueTxn.REFUND));
        for (StoredValueTxn txn : txns) {
            StoredValueRecordDTO dto = new StoredValueRecordDTO();
            if (StoredValueTxn.REFUND.equals(txn.getOperationType())) {
                dto.setType("REFUND");
                dto.setTitle("储值退回");
            } else {
                dto.setType("CONSUME");
                dto.setTitle("余额支付");
            }
            dto.setAmount(txn.getAmount());
            dto.setBizNo(txn.getBizNo());
            dto.setTime(txn.getCreateTime());
            all.add(dto);
        }

        // 时间倒序（最新在前）；时间相同时用 bizNo 稳定排序避免分页错乱
        all.sort(Comparator.comparing(StoredValueRecordDTO::getTime,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .reversed()
                .thenComparing(StoredValueRecordDTO::getBizNo,
                        Comparator.nullsLast(Comparator.naturalOrder())));

        long total = all.size();
        int from = (int) Math.min((current - 1) * size, total);
        int to = (int) Math.min(from + size, total);
        List<StoredValueRecordDTO> records = all.subList(from, to);
        return PageResult.of(records, current, size, total);
    }

    /** 我的储值订单（分页）；status 由 pay_status 推导下发。 */
    public PageResult<StoredValueOrder> myOrders(Long userId, long current, long size) {
        Page<StoredValueOrder> page = orderMapper.selectPage(
                new Page<>(current, size),
                new LambdaQueryWrapper<StoredValueOrder>()
                        .eq(StoredValueOrder::getUserId, userId)
                        .orderByDesc(StoredValueOrder::getId));
        List<StoredValueOrder> records = page.getRecords().stream()
                .map(StoredValueService::withDerivedStatus)
                .toList();
        return PageResult.of(records, page.getCurrent(), page.getSize(), page.getTotal());
    }

    /**
     * 超时未支付储值订单批量关单（P0 兜底扫描，供定时任务调用）。
     *
     * <p>只关闭「pay_status = UNPAID 且创建时间超过 15 分钟」的订单；
     * 已支付 / 已取消订单一律不动。以 pay_status = UNPAID 为条件做原子更新，
     * 并发安全，与 {@link #cancelOrder} 的语义一致。
     *
     * @param limit 单批最大处理条数
     * @return 本次实际关闭的订单数
     */
    public int closeExpiredUnpaid(int limit) {
        LocalDateTime deadline = LocalDateTime.now().minusMinutes(PAYMENT_WINDOW_MINUTES);
        List<StoredValueOrder> expired = orderMapper.selectList(
                new LambdaQueryWrapper<StoredValueOrder>()
                        .eq(StoredValueOrder::getPayStatus, PAY_UNPAID)
                        .lt(StoredValueOrder::getCreateTime, deadline)
                        .last("limit " + Math.max(1, limit)));
        if (expired.isEmpty()) {
            return 0;
        }
        int closed = 0;
        for (StoredValueOrder order : expired) {
            StoredValueOrder patch = new StoredValueOrder();
            patch.setId(order.getId());
            patch.setPayStatus(PAY_CANCELED);
            int affected = orderMapper.update(patch,
                    new LambdaQueryWrapper<StoredValueOrder>()
                            .eq(StoredValueOrder::getId, order.getId())
                            .eq(StoredValueOrder::getPayStatus, PAY_UNPAID));
            if (affected > 0) {
                closed++;
            }
        }
        if (closed > 0) {
            log.warn("储值订单超时关单 sweep closed={} deadline={}", closed, deadline);
        }
        return closed;
    }

    /** 单个订单视图（供小程序支付后主动查单） */
    public StoredValueOrder orderView(Long userId, String orderNo) {
        StoredValueOrder order = requireByOrderNo(orderNo);
        if (!order.getUserId().equals(userId)) {
            // 不区分「不存在」与「非本人」，避免探测他人订单号
            throw new BusinessException(ResultCode.NOT_FOUND, "储值订单不存在");
        }
        return withDerivedStatus(order);
    }

    /**
     * 储值订单状态推导：业务上只有「待支付」与「已完成」两种（充值成功即入账）。
     * pay_status = PAID -> COMPLETED，其余（UNPAID）-> CREATED。
     */
    private static StoredValueOrder withDerivedStatus(StoredValueOrder order) {
        boolean paid = PAY_PAID.equalsIgnoreCase(order.getPayStatus());
        boolean canceled = PAY_CANCELED.equalsIgnoreCase(order.getPayStatus());
        order.setStatus(canceled ? "CANCELED" : (paid ? "COMPLETED" : "CREATED"));
        order.setPackageImage("/assets/images/3x/stored-value-banner.jpg");
        return order;
    }

    private String nextNo(String prefix) {
        return prefix + LocalDateTime.now().format(NO_FMT)
                + String.format("%04d", ThreadLocalRandom.current().nextInt(10000));
    }
}
