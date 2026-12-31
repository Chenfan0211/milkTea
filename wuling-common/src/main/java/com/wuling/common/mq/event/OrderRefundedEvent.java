package com.wuling.common.mq.event;

import java.io.Serializable;
import java.util.Map;

/**
 * 退款冲正事件（第 6 期）。
 *
 * <p>由 trade 服务在退款成功后发布，finance 服务消费并冲正待结算台账。
 *
 * <p><b>重要</b>：退款侧的「订单是否已结算」前置校验**不走事件**，
 * 而是由 trade 同步查询结算状态（否则存在资金穿透窗口）。
 * 本事件只负责「冲正」这一动作。
 */
public class OrderRefundedEvent implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 订单号 */
    private String orderNo;
    /** 订单 ID */
    private Long orderId;
    /** 退款金额（分） */
    private Long refundAmount;
    /** 退款单号 */
    private String refundNo;
    /** 退款比例（本次退款/订单实付，万分比；缺省 10000=全退，兼容旧事件） */
    private Integer refundRatio;
    /** 商城部分退货按主体与平台两部分精确冲正；为空时兼容原比例冲正。 */
    private Map<Long, Long> subjectRefundAmounts;
    private Long platformCommissionRefund;
    private Long platformBonusRefund;
    private Long platformCommissionOriginal;
    private Long platformBonusOriginal;
    private Long promotionCommissionRefund;
    private Long promotionRegionRefund;

    public Long getPromotionCommissionRefund() { return promotionCommissionRefund; }
    public void setPromotionCommissionRefund(Long value) { promotionCommissionRefund = value; }
    public Long getPromotionRegionRefund() { return promotionRegionRefund; }
    public void setPromotionRegionRefund(Long value) { promotionRegionRefund = value; }

    public String getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    public Long getOrderId() {
        return orderId;
    }

    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    public Long getRefundAmount() {
        return refundAmount;
    }

    public void setRefundAmount(Long refundAmount) {
        this.refundAmount = refundAmount;
    }

    public String getRefundNo() {
        return refundNo;
    }

    public void setRefundNo(String refundNo) {
        this.refundNo = refundNo;
    }

    public Integer getRefundRatio() {
        return refundRatio;
    }

    public void setRefundRatio(Integer refundRatio) {
        this.refundRatio = refundRatio;
    }

    public Map<Long, Long> getSubjectRefundAmounts() { return subjectRefundAmounts; }
    public void setSubjectRefundAmounts(Map<Long, Long> value) { subjectRefundAmounts = value; }
    public Long getPlatformCommissionRefund() { return platformCommissionRefund; }
    public void setPlatformCommissionRefund(Long value) { platformCommissionRefund = value; }
    public Long getPlatformBonusRefund() { return platformBonusRefund; }
    public void setPlatformBonusRefund(Long value) { platformBonusRefund = value; }
    public Long getPlatformCommissionOriginal() { return platformCommissionOriginal; }
    public void setPlatformCommissionOriginal(Long value) { platformCommissionOriginal = value; }
    public Long getPlatformBonusOriginal() { return platformBonusOriginal; }
    public void setPlatformBonusOriginal(Long value) { platformBonusOriginal = value; }
}
