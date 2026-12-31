package com.wuling.trade.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("orders")
public class Order {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String orderNo;
    private String clientRequestId;
    /** STORE=store order, MALL=online mall order. */
    private String orderType;
    private Long userId;
    private Long storeSubjectId;
    /** Split rule snapshot captured at order creation. */
    private Long splitRuleId;
    private String splitRuleSnapshot;
    private Long channelSubjectId;
    /** 商城订单下单时快照的团长用户与主体。 */
    private Long leaderUserId;
    private Long leaderSubjectId;
    /** SELF / OTHER / PLATFORM. Null for historic orders. */
    private String leaderAttributionType;
    private Long promotionOwnerUserId;
    private Long promotionOwnerSubjectId;
    private Long promotionRuleVersion;
    private String promotionSnapshot;
    private Boolean promotionFirstOrder;
    private Long promotionCommission;
    private Long promotionRegionReward;
    private Long promotionSettlementPaid;
    private Long promotionSettlementCost;
    private Long promotionSettlementRefundMaxId;
    /** 收货完成时冻结的通用入账净额及历史审计截止号。 */
    private Long fundingSettlementPaid;
    private Long fundingSettlementRefundMaxId;
    private String mealType;
    private LocalDateTime pickupTime;
    private String status;
    private String payStatus;
    /** 支付渠道：WXPAY / STORED_VALUE。 */
    private String payChannel;
    private String pickupCode;
    private Long totalAmount;
    private Long originalAmount;
    private Long discountAmount;
    private Long paidAmount;
    private Long couponId;
    private Long couponDiscount;
    /** 使用储值余额支付时产生的立减金额（分）。 */
    private Long storedValueDiscount;
    private Long pointsUsed;
    private Long pointsEarned;
    private String refundStatus;
    private String remark;
    private LocalDateTime createTime;
    private LocalDateTime payTime;
    private LocalDateTime verifyTime;
    private LocalDateTime shippedTime;
    private LocalDateTime autoCompleteTime;
    private LocalDateTime completeTime;
    private LocalDateTime updateTime;

    @TableLogic
    private Integer deleted;
}
