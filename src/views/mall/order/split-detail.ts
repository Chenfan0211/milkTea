import type { MallOrder, MallOrderSplit } from '@/service/api/mall';

export interface SplitPart {
  original: number | null;
  refunded: number | null;
  net: number | null;
}

function amount(value: number | null | undefined): number | null {
  return value == null || !Number.isFinite(Number(value)) ? null : Number(value);
}

function part(
  split: MallOrderSplit | null | undefined,
  originalKey: keyof MallOrderSplit,
  refundedKey: keyof MallOrderSplit,
  netKey: keyof MallOrderSplit,
  hasRefund: boolean
): SplitPart {
  const original = amount(split?.[originalKey] as number | null | undefined);
  return {
    original,
    refunded: amount(split?.[refundedKey] as number | null | undefined) ?? (hasRefund ? null : 0),
    net: amount(split?.[netKey] as number | null | undefined) ?? (hasRefund ? null : original)
  };
}

export function describeMallSplit(row: MallOrder) {
  const ruleVersion = row.promotionRuleVersion ?? row.split?.promotionRuleVersion;
  const isPromotion = ruleVersion != null;
  const ownerUserId = row.promotionOwnerUserId ?? row.split?.promotionOwnerUserId;
  const ownerSubjectId = row.promotionOwnerSubjectId ?? row.split?.promotionOwnerSubjectId;
  const firstOrder = row.promotionFirstOrder ?? row.split?.promotionFirstOrder;
  const attribution = isPromotion
    ? ownerUserId != null
      ? '直属粉丝归属'
      : '自然流量（无归属）'
    : row.leaderAttributionType === 'SELF'
      ? '本人团长价，本单团长佣金 0'
      : row.leaderAttributionType === 'OTHER'
        ? '归属团长'
        : row.leaderAttributionType === 'PLATFORM'
          ? '未绑定团长，佣金归平台'
          : '历史归属未记录';
  const state = row.split?.snapshotNo
    ? '已分账'
    : row.status === 'CANCELED'
      ? '未产生分账'
      : row.status === 'COMPLETED' || row.status === 'REFUNDED'
        ? '暂无分账快照，请核对账务'
        : '待分账';
  const hasRefund = Boolean(row.refundStatus && row.refundStatus !== 'NONE') || row.status === 'REFUNDED';
  const platform = part(row.split, 'platformShare', 'refundPlatform', 'netPlatform', hasRefund);
  const supplier = part(row.split, 'costTotal', 'refundSupplier', 'netSupplier', hasRefund);
  const leader = part(row.split, 'leaderShare', 'refundLeader', 'netLeader', hasRefund);
  const promotionSplit = row.split?.snapshotNo
    ? {
        ...row.split,
        promotionCommission: row.split.promotionCommission ?? row.promotionCommission,
        promotionRegionReward: row.split.promotionRegionReward ?? row.promotionRegionReward
      }
    : null;
  const commission = isPromotion
    ? part(promotionSplit, 'promotionCommission', 'refundPromotionCommission', 'netPromotionCommission', hasRefund)
    : leader;
  const region = isPromotion
    ? part(
        promotionSplit,
        'promotionRegionReward',
        'refundPromotionRegionReward',
        'netPromotionRegionReward',
        hasRefund
      )
    : { original: null, refunded: null, net: null };
  const promotionTotalOriginal =
    isPromotion && commission.original != null && region.original != null
      ? commission.original + region.original
      : null;
  const promotionTotalRefunded = isPromotion
    ? (amount(row.split?.refundPromotionTotal ?? row.refundPromotionTotal) ??
      (commission.refunded != null && region.refunded != null ? commission.refunded + region.refunded : null))
    : null;
  const promotionTotalNet =
    promotionTotalOriginal != null && promotionTotalRefunded != null
      ? promotionTotalOriginal - promotionTotalRefunded
      : null;
  const legacy =
    (amount(row.split?.storeShare) ?? 0) +
    (amount(row.split?.channelShare) ?? 0) +
    (amount(row.split?.investorShare) ?? 0);
  const fundingPaid = amount(row.split?.fundingPaidAmount) ?? amount(row.paidAmount);
  const totalCheck =
    row.split?.snapshotNo &&
    platform.original != null &&
    supplier.original != null &&
    commission.original != null &&
    (!isPromotion || region.original != null) &&
    fundingPaid != null
      ? platform.original + supplier.original + commission.original + (region.original ?? 0) + legacy === fundingPaid
      : null;
  return {
    attribution,
    state,
    isPromotion,
    ownershipUserId: isPromotion
      ? ownerUserId == null
        ? '—'
        : String(ownerUserId)
      : row.leaderUserId == null
        ? '—'
        : String(row.leaderUserId),
    ownershipSubjectId: isPromotion
      ? ownerSubjectId == null
        ? '—'
        : String(ownerSubjectId)
      : row.leaderSubjectId == null
        ? '—'
        : String(row.leaderSubjectId),
    orderType: isPromotion ? (firstOrder == null ? '收货后判定' : firstOrder ? '首单' : '复购') : '历史团长规则',
    ruleVersion: ruleVersion == null ? '—' : String(ruleVersion),
    leaderUserId: row.leaderUserId == null ? '—' : String(row.leaderUserId),
    leaderSubjectId: row.leaderSubjectId == null ? '—' : String(row.leaderSubjectId),
    platform,
    supplier,
    leader,
    commission,
    region,
    promotionTotal: { original: promotionTotalOriginal, refunded: promotionTotalRefunded, net: promotionTotalNet },
    legacy,
    totalCheck
  };
}
