package com.wuling.marketing.service;

import com.wuling.marketing.entity.StoredValueTxn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;

/** 储值余额来源台账；调用者已持有 app_user 的余额行锁，全部写入同一个事务。 */
@Service
public class StoredValueFundingService {
    private final JdbcTemplate jdbc;

    public StoredValueFundingService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Lot(long id, long remaining) { }
    record Portion(long id, long amount) { }

    /** 按入参排序顺序分配；扣款用 FIFO，退款反向恢复原消费批次。 */
    static List<Portion> take(long amount, List<Lot> lots) {
        List<Portion> portions = new ArrayList<>();
        long left = amount;
        for (Lot lot : lots) {
            long part = Math.min(left, lot.remaining());
            if (part > 0) portions.add(new Portion(lot.id(), part));
            left -= part;
            if (left == 0) break;
        }
        if (left != 0) throw new IllegalStateException("储值来源批次余额不足");
        return portions;
    }

    public void recordRecharge(long userId, String orderNo, long amount, String transactionId, String channel, String merchantNo) {
        String actual = ("WXPAY".equals(channel) || "YEEPAY".equals(channel))
                && transactionId != null && !transactionId.isBlank() ? channel : "UNKNOWN";
        newLot(userId, orderNo, actual, transactionId, merchantNo, amount);
    }

    public boolean matchesRecharge(long userId,String orderNo,long amount,String transactionId,String channel,String merchantNo){
        Long count=jdbc.queryForObject("select count(*) from stored_value_funding_lot where user_id=? and source_no=? and amount=? and transaction_id=? and source_channel=? and merchant_no=?",
                Long.class,userId,orderNo,amount,transactionId,channel,merchantNo);
        if (count != null && count == 1) return true;

        // 已入账历史充值未建来源批次，不能因重复通知重建本金或改写旧余额。
        // 如果来源批次已经存在，则必须与其完全匹配，禁止回退到历史凭证校验。
        Long existingLots = jdbc.queryForObject("select count(*) from stored_value_funding_lot where source_no=?", Long.class, orderNo);
        if (existingLots == null || existingLots != 0) return false;

        // 历史版本用 PAY+数字创建预支付单，成功时仅更新营销订单，支付单可能仍为 PAYING。
        // 新版使用 CZPAY- 固定支付号，必须存在来源批次。这里读取已提交凭证，不能锁 trade 正在处理的支付行。
        List<Boolean> historicalPayments = jdbc.query("select payment_no,order_no,biz_no,amount,channel,transaction_id,fund_merchant_no,standard_status from payment where biz_type='STORED_VALUE' and deleted=0 and (order_no=? or biz_no=?)",
                (rs, row) -> {
                    String paymentNo = rs.getString("payment_no");
                    String originalOrder = rs.getString("order_no");
                    String originalBiz = rs.getString("biz_no");
                    String originalTransaction = rs.getString("transaction_id");
                    String originalMerchant = rs.getString("fund_merchant_no");
                    String status = rs.getString("standard_status");
                    return paymentNo != null && paymentNo.matches("PAY[0-9]+")
                            && (!StringUtils.hasText(originalOrder) || orderNo.equals(originalOrder))
                            && (!StringUtils.hasText(originalBiz) || orderNo.equals(originalBiz))
                            && rs.getLong("amount") == amount && channel.equals(rs.getString("channel"))
                            && (!StringUtils.hasText(originalTransaction) || transactionId.equals(originalTransaction))
                            && (!StringUtils.hasText(originalMerchant) || merchantNo.equals(originalMerchant))
                            && ("PAYING".equals(status) || "PAID".equals(status));
                }, orderNo, orderNo);
        return !historicalPayments.isEmpty() && historicalPayments.stream().allMatch(Boolean.TRUE::equals);
    }

    public void recordPay(StoredValueTxn txn) {
        // 已执行 addBalance，余额读为扣款后；把扣款前缺少来源的旧余额直接记为 UNKNOWN。
        Long after = jdbc.queryForObject("select balance from app_user where id=? for update", Long.class, txn.getUserId());
        if (after == null) throw new IllegalStateException("储值账户不存在");
        long before = Math.addExact(after, txn.getAmount());
        List<Lot> lots = lots(txn.getUserId());
        long tracked = lots.stream().mapToLong(Lot::remaining).sum();
        if (tracked > before) throw new IllegalStateException("储值来源台账大于用户余额，请核查");
        if (tracked < before) {
            newLot(txn.getUserId(), "LEGACY:" + txn.getId(), "UNKNOWN", null, null, before - tracked);
            lots = lots(txn.getUserId());
        }
        for (Portion portion : take(txn.getAmount(), lots)) {
            requireOne(jdbc.update("update stored_value_funding_lot set remaining_amount=remaining_amount-? where id=? and remaining_amount>=?",
                    portion.amount(), portion.id(), portion.amount()));
            requireOne(jdbc.update("insert into stored_value_funding_use(pay_txn_id,lot_id,amount,lot_epoch) select ?,id,?,return_epoch from stored_value_funding_lot where id=?",
                    txn.getId(), portion.amount(), portion.id()));
        }
    }

    public void recordRefund(StoredValueTxn txn) {
        String original = paymentBizNo(txn.getBizNo());
        List<Long> payIds = jdbc.queryForList("select id from stored_value_txn where biz_no=? and user_id=? and operation_type='PAY' and status='SUCCESS' for update",
                Long.class, original, txn.getUserId());
        if (payIds.size() > 1) throw new IllegalStateException("储值原扣款记录异常");
        if (payIds.isEmpty()) {
            // V55 以前的订单或迁移缺少扣款凭证，保留退款到账，但来源不能冒认为已实收渠道。
            String orderNo = original.substring(4);
            List<Long> paidAmounts = jdbc.queryForList("select paid_amount from orders where order_no=? and user_id=? and pay_channel='STORED_VALUE' and deleted=0",
                    Long.class, orderNo, txn.getUserId());
            if (paidAmounts.size() != 1) throw new IllegalStateException("储值退款缺少原消费凭证");
            validateHistoricalRefund(txn, orderNo, paidAmounts.get(0));
            newLot(txn.getUserId(), "REFUND:" + txn.getId(), "UNKNOWN", null, null, txn.getAmount());
            return;
        }
        long payId = payIds.get(0);
        List<Lot> remaining = jdbc.query("select id,amount-returned_amount from stored_value_funding_use where pay_txn_id=? order by id desc for update",
                (rs, row) -> new Lot(rs.getLong(1), rs.getLong(2)), payId);
        if (remaining.isEmpty()) {
            // 历史扣款已确实存在但无法归属充值，回到 UNKNOWN；同时校验累计退款上限。
            long paid = jdbc.queryForObject("select amount from stored_value_txn where id=?", Long.class, payId);
            validateHistoricalRefund(txn, original.substring(4), paid);
            newLot(txn.getUserId(), "REFUND:" + txn.getId(), "UNKNOWN", null, null, txn.getAmount());
            return;
        }
        for (Portion portion : take(txn.getAmount(), remaining)) {
            Long lotId = jdbc.queryForObject("select lot_id from stored_value_funding_use where id=?", Long.class, portion.id());
            requireOne(jdbc.update("update stored_value_funding_use set returned_amount=returned_amount+? where id=? and amount-returned_amount>=?",
                    portion.amount(), portion.id(), portion.amount()));
            requireOne(jdbc.update("update stored_value_funding_lot set remaining_amount=remaining_amount+?,return_epoch=return_epoch+1 where id=? and remaining_amount+?<=amount",
                    portion.amount(), lotId, portion.amount()));
            requireOne(jdbc.update("insert into stored_value_funding_return(refund_txn_id,use_id,amount,source_epoch) select ?,?,?,return_epoch from stored_value_funding_lot where id=?",
                    txn.getId(), portion.id(), portion.amount(), lotId));
        }
    }

    private void validateHistoricalRefund(StoredValueTxn txn, String orderNo, long originalAmount) {
        long olderRefund = jdbc.queryForObject("select coalesce(sum(amount),0) from stored_value_txn where user_id=? and status='SUCCESS' and operation_type='REFUND' and (biz_no=? or biz_no=? or biz_no like ?)",
                Long.class, txn.getUserId(), "REFUND:" + orderNo, "COMP:" + orderNo, "REFUND:" + orderNo + ":AS:%");
        if (txn.getAmount() > originalAmount - olderRefund) throw new IllegalStateException("累计储值退款超过原扣款");
    }

    private List<Lot> lots(long userId) {
        return jdbc.query("select id,remaining_amount from stored_value_funding_lot where user_id=? and remaining_amount>0 order by case when source_no like 'LEGACY:%' then 0 else 1 end,id for update",
                (rs, row) -> new Lot(rs.getLong(1), rs.getLong(2)), userId);
    }

    private void newLot(long userId, String sourceNo, String channel, String transactionId, String merchantNo, long amount) {
        requireOne(jdbc.update("insert into stored_value_funding_lot(user_id,source_no,source_channel,transaction_id,merchant_no,amount,remaining_amount) values(?,?,?,?,?,?,?)",
                userId, sourceNo, channel, transactionId, merchantNo, amount, amount));
    }

    private static String paymentBizNo(String refundNo) {
        String prefix = refundNo.startsWith("REFUND:") ? "REFUND:" : refundNo.startsWith("COMP:") ? "COMP:" : null;
        if (prefix == null) throw new IllegalStateException("储值退款缺少原业务号");
        String orderNo = refundNo.substring(prefix.length()).split(":", 2)[0];
        if (orderNo.isBlank()) throw new IllegalStateException("储值退款原业务号无效");
        return "PAY:" + orderNo;
    }

    private static void requireOne(int rows) {
        if (rows != 1) throw new IllegalStateException("储值来源记账失败");
    }
}
