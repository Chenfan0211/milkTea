package com.wuling.common.mq.event;

import java.io.Serializable;
import java.util.List;

/**
 * 核销分账事件（第 6 期）。
 *
 * <p>由 trade 服务在订单核销后发布，finance 服务消费并执行五方分账。
 *
 * <p>为什么要传这么多字段而不是只传 orderId：
 * 分账需要「订单支付金额、门店/渠道主体、商品明细分摊」等信息。
 * 若只传 orderId，finance 就得反查 trade 的订单表 —— 又是一层跨服务依赖。
 * 核销时这些数据已在 trade 内存中，直接随事件携带最省事，
 * 也让 finance 的分账逻辑不依赖上游表结构（更彻底的服务边界）。
 *
 * <p>注意：字段需保持向后兼容（消费端忽略未知字段），
 * 后续新增字段不要改动已有字段语义。
 */
public class OrderVerifiedEvent implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 订单 ID */
    private Long orderId;
    /** 订单号 */
    private String orderNo;
    /** 实付金额（分） */
    private Long paidAmount;
    /** 明细条数 */
    private Integer itemCount;
    /** 门店主体 ID */
    private Long storeSubjectId;
    /** 渠道主体 ID（可空） */
    private Long channelSubjectId;
    /** 首个商品 ID（用于解析分账规则；可空） */
    private Long firstProductId;
    /** 下单时的分账规则 id（兼容旧消费端）。 */
    private Long splitRuleId;
    /** 商城订单标记：true=商城订单（门店无提成），false/null=门店订单 */
    private Boolean mallOrder;
    /** 订单用户归属团长主体 ID（商城订单；无团长时为空） */
    private Long leaderSubjectId;
    /** 新版商城归属快照；旧事件为空。 */
    private MallPromotionSnapshot promotionSnapshot;
    private Boolean promotionFirstOrder;
    private String promotionCompletedDate;
    /** 下单时不可变分账规则参数；商城订单优先使用。 */
    private SplitRuleSnapshot splitRuleSnapshot;
    /** 平台佣金（分） */
    private Long platformCommission;
    /** 明细：供应商主体 + 金额（用于供应商份额按明细分摊） */
    private List<Line> lines;

    /** 明细行 */
    public static class Line implements Serializable {
        private static final long serialVersionUID = 1L;

        /** 供应商主体 ID（可空，空则该行的供应商份额无法归属） */
        private Long supplierSubjectId;
        /** 行金额（分） */
        private Long amount;
        /** 平台提成单价（分/件）；分账时按「单价 × 件数」汇总 */
        private Long platformCommission;
        /** 成本单价（分/件）；供应商分账按「成本单价 × 件数」直给 */
        private Long costPrice;
        /** 分销佣金单价（分/件）；分账时按「单价 × 件数」汇总归团长 */
        private Long distributionCommission;
        /**
         * 该明细的商品件数（quantity）。
         *
         * <p>成本合计与平台提成都必须乘以件数才能与订单实付对齐，故件数随事件下发；
         * 缺失时按 1 件兜底（见构造方法），避免历史消息重放时把成本算成 0。
         */
        private Integer quantity;

        public Line() {
        }

        public Line(Long supplierSubjectId, Long amount) {
            this.supplierSubjectId = supplierSubjectId;
            this.amount = amount;
        }

        public Line(Long supplierSubjectId, Long amount, Long platformCommission, Long costPrice) {
            this(supplierSubjectId, amount, platformCommission, costPrice, null);
        }

        public Line(Long supplierSubjectId, Long amount, Long platformCommission, Long costPrice, Integer quantity) {
            this(supplierSubjectId, amount, platformCommission, costPrice, quantity, null);
        }

        public Line(Long supplierSubjectId, Long amount, Long platformCommission, Long costPrice,
                Integer quantity, Long distributionCommission) {
            this.supplierSubjectId = supplierSubjectId;
            this.amount = amount;
            this.platformCommission = platformCommission;
            this.costPrice = costPrice;
            this.distributionCommission = distributionCommission;
            this.quantity = quantity == null ? 1 : quantity;
        }

        public Long getSupplierSubjectId() {
            return supplierSubjectId;
        }

        public void setSupplierSubjectId(Long supplierSubjectId) {
            this.supplierSubjectId = supplierSubjectId;
        }

        public Long getAmount() {
            return amount;
        }

        public void setAmount(Long amount) {
            this.amount = amount;
        }

        public Long getPlatformCommission() {
            return platformCommission;
        }

        public void setPlatformCommission(Long platformCommission) {
            this.platformCommission = platformCommission;
        }

        public Long getCostPrice() {
            return costPrice;
        }

        public void setCostPrice(Long costPrice) {
            this.costPrice = costPrice;
        }

        public Integer getQuantity() {
            return quantity;
        }

        public void setQuantity(Integer quantity) {
            this.quantity = quantity;
        }

        public Long getDistributionCommission() {
            return distributionCommission;
        }

        public void setDistributionCommission(Long distributionCommission) {
            this.distributionCommission = distributionCommission;
        }
    }

    public Long getOrderId() {
        return orderId;
    }

    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    public String getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    public Long getPaidAmount() {
        return paidAmount;
    }

    public void setPaidAmount(Long paidAmount) {
        this.paidAmount = paidAmount;
    }

    public Integer getItemCount() {
        return itemCount;
    }

    public void setItemCount(Integer itemCount) {
        this.itemCount = itemCount;
    }

    public Long getStoreSubjectId() {
        return storeSubjectId;
    }

    public void setStoreSubjectId(Long storeSubjectId) {
        this.storeSubjectId = storeSubjectId;
    }

    public Long getChannelSubjectId() {
        return channelSubjectId;
    }

    public void setChannelSubjectId(Long channelSubjectId) {
        this.channelSubjectId = channelSubjectId;
    }

    public SplitRuleSnapshot getSplitRuleSnapshot() {
        return splitRuleSnapshot;
    }

    public void setSplitRuleSnapshot(SplitRuleSnapshot splitRuleSnapshot) {
        this.splitRuleSnapshot = splitRuleSnapshot;
    }

    public Long getSplitRuleId() {
        return splitRuleId;
    }

    public void setSplitRuleId(Long splitRuleId) {
        this.splitRuleId = splitRuleId;
    }

    public Long getFirstProductId() {
        return firstProductId;
    }

    public void setFirstProductId(Long firstProductId) {
        this.firstProductId = firstProductId;
    }

    public Long getPlatformCommission() {
        return platformCommission;
    }

    public void setPlatformCommission(Long platformCommission) {
        this.platformCommission = platformCommission;
    }

    public Boolean getMallOrder() {
        return mallOrder;
    }

    public void setMallOrder(Boolean mallOrder) {
        this.mallOrder = mallOrder;
    }

    public Long getLeaderSubjectId() {
        return leaderSubjectId;
    }

    public void setLeaderSubjectId(Long leaderSubjectId) {
        this.leaderSubjectId = leaderSubjectId;
    }

    public MallPromotionSnapshot getPromotionSnapshot() { return promotionSnapshot; }
    public void setPromotionSnapshot(MallPromotionSnapshot value) { promotionSnapshot = value; }
    public Boolean getPromotionFirstOrder() { return promotionFirstOrder; }
    public void setPromotionFirstOrder(Boolean value) { promotionFirstOrder = value; }
    public String getPromotionCompletedDate() { return promotionCompletedDate; }
    public void setPromotionCompletedDate(String value) { promotionCompletedDate = value; }

    public List<Line> getLines() {
        return lines;
    }

    public void setLines(List<Line> lines) {
        this.lines = lines;
    }
}
