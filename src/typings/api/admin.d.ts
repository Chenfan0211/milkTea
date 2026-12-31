declare namespace Api {
  namespace Admin {
    interface PageQuery {
      current: number;
      size: number;
    }

    interface PageResult<T> {
      records: T[];
      current: number;
      size: number;
      total: number;
    }

    interface Platform {
      code: string;
      name: string;
      type: string;
      accountStatus: string;
      accountInfo: string;
      signStatus: string;
      createTime: string;
    }

    interface Store {
      code: string;
      name: string;
      city: string;
      businessStatus: string;
      manager: string;
      location: string;
      investorName: string;
      createTime: string;
    }

    interface Channel {
      code: string;
      name: string;
      location: string;
      storeType: string;
      boundStoreIds: string[];
      boundStoreCount: number;
      createTime: string;
    }

    interface Investor {
      code: string;
      name: string;
      investableStoreCount: number;
      relatedStore: string;
      signStatus: string;
      createTime: string;
    }

    interface Supplier {
      code: string;
      name: string;
      productCount: number;
      status: string;
      createTime: string;
    }

    interface Role {
      code: string;
      name: string;
      dataScope: string;
      createTime: string;
    }

    interface WechatBinding {
      openId: string;
      nickName: string;
      userId: string;
      roles: string[];
      bindStatus: string;
      lastLogin: string;
    }

    interface RoleGrant {
      userId: string;
      role: string;
      subject: string;
      dataScope: string;
      grantBy: string;
      grantTime: string;
      status: string;
    }

    interface Product {
      id: number;
      /** 与小程序 user-h5/data/mock.js 商品 ID 对齐，如 classic-001 */
      productId: string;
      code: string;
      name: string;
      category: string;
      specCount: number;
      price: number;
      originalPrice: number;
      description: string;
      store: string;
      stores: string[];
      onSale: string;
      splitReady: string;
      /** 逻辑删除标记，删除数据保留但不展示 */
      deleted?: boolean;
      deletedAt?: string;
      deleteReason?: string;
    }

    interface Spec {
      group: string;
      name: string;
      options: string[];
      order: number;
    }

    interface SplitRule {
      code: string;
      name: string;
      scope: string;
      /** 门店每件提成（分） */
      storeRatio: number;
      /** 资源方每件提成（分） */
      channelRatio: number;
      /** 投资人提成比例（万分比） */
      investorRatio: number;
      /** 投资人当月累计达标额（分，必填） */
      investorThresholdAmount: number;
      /** 达标后投资人比例（万分比） */
      investorRatioAfter: number;
      status: string;
    }

    interface Order {
      id: number;
      /** 订单号，与小程序 orderInfo.orderNo 对齐，如 WX202609160001 */
      orderNo: string;
      store: string;
      user: string;
      summary: string;
      /** 实付金额（分），与小程序 amount(元)*100 对齐 */
      paidAmount: number;
      status: 'CREATED' | 'PAID' | 'COMPLETED' | 'CANCELED';
      payStatus: 'PAID' | 'UNPAID';
      pickupCode: string;
      createTime: string;
    }

    interface Payment {
      merchantOrderNo: string;
      paymentNo: string;
      amount: number;
      channel: string;
      thirdStatus: string;
      standardStatus: string;
      callbackTime: string;
    }

    interface Refund {
      refundNo: string;
      orderNo: string;
      amount: number;
      status: string;
      reason?: string;
      thirdRefundNo?: string;
      store?: string;
      summary?: string;
      applyTime: string;
      completeTime?: string;
    }

    interface VerifyRecord {
      verifyCode: string;
      orderNo: string;
      store: string;
      operator: string;
      device: string;
      /** 核销类型：'订单'=点单奶茶, '兑换'=兑换礼品 */
      type: string;
      result: string;
      time: string;
    }

    interface SplitSnapshot {
      snapshotNo: string;
      orderNo: string;
      orderType: 'STORE' | 'MALL';
      parties: string;
      platformAmount: number;
      storeAmount: number;
      channelAmount: number;
      investorAmount: number;
      supplierAmount: number;
      leaderAmount: number;
      promotionRuleVersion?: number | string | null;
      promotionOwnerUserId?: number | null;
      promotionOwnerSubjectId?: number | null;
      promotionFirstOrder?: boolean | null;
      promotionCommission?: number | null;
      promotionRegionReward?: number | null;
      refundPromotionCommission?: number | null;
      refundPromotionRegionReward?: number | null;
      netPromotionCommission?: number | null;
      netPromotionRegionReward?: number | null;
      platformCommission: number;
      platformBonus: number;
      totalCheck: string;
      status: string;
      createTime: string;
    }

    interface ReconcileIssue {
      issueType: string;
      orderNo: string;
      systemValue: string;
      thirdValue: string;
      diffAmount: number;
      foundTime: string;
      status: string;
    }

    interface AuditLog {
      time: string;
      operator: string;
      module: string;
      action: string;
      target: string;
      beforeValue: string;
      afterValue: string;
      reason: string;
      ip: string;
    }

    interface FeatureFlag {
      code: string;
      name: string;
      defaultStatus: string;
      currentStatus: string;
      openCondition: string;
    }

    /**
     * 茶机设备台账（慧养智萃茶机队列对接）。
     *
     * 字段名与后端 AdminDeviceDTO 一一对应：
     * CI 的 DedicatedEndpointConsistencyTest 会校验页面直读列与后端返回字段一致。
     */
    interface Device {
      id: number;
      deviceSn: string;
      deviceName: string | null;
      alias: string | null;
      storeSubjectId: number | null;
      storeName: string | null;
      onlineStatus: string | null;
      lastReportTime: string | null;
      lastStatusChangeTime: string | null;
      enabled: number | null;
      remark: string | null;
      bindTime: string | null;
      createTime: string | null;
    }

    /** 设备↔门店绑定历史一条记录 */
    interface DeviceBinding {
      id: number;
      action: string;
      actionLabel: string;
      storeSubjectId: number | null;
      storeName: string | null;
      bindTime: string | null;
      unbindTime: string | null;
      operator: string | null;
      remark: string | null;
      createTime: string | null;
    }
  }
}
