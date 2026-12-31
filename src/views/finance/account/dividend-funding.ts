import type { PromotionDividendDetail } from '@/service/api/promotion';

export const fundingLabels = {
  AVAILABLE: '渠道资金可用',
  PENDING_CHANNEL: '待渠道清算',
  RETURN_PENDING: '待渠道退回'
} as const;

export function fundingStatusLabel(status?: string | null): string {
  if (status === 'AVAILABLE' || status === 'PENDING_CHANNEL' || status === 'RETURN_PENDING')
    return fundingLabels[status];
  return '渠道状态未知';
}

// 历史记录及未返回字段不能当作零金额或已清算处理。
export function channelMoney(value?: number | null): string {
  return typeof value === 'number' && Number.isFinite(value) ? `¥${(value / 100).toFixed(2)}` : '—';
}

type ChannelField =
  | 'wxAmount'
  | 'yeepayAmount'
  | 'yeepayConfirmedAmount'
  | 'otherAmount'
  | 'pendingChannelAmount'
  | 'pendingReturnAmount';

function sumChannel(rows: PromotionDividendDetail[], field: ChannelField): number | null {
  if (!rows.every(row => typeof row[field] === 'number' && Number.isFinite(row[field]))) return null;
  return rows.reduce((sum, row) => sum + (row[field] ?? 0), 0);
}

export function summarizeDividendFunding(rows: PromotionDividendDetail[]) {
  const wxAmount = sumChannel(rows, 'wxAmount');
  const yeepayAmount = sumChannel(rows, 'yeepayAmount');
  const otherAmount = sumChannel(rows, 'otherAmount');
  const pendingChannelAmount = sumChannel(rows, 'pendingChannelAmount');
  const yeepayConfirmedAmount = sumChannel(rows, 'yeepayConfirmedAmount');
  const pendingReturnAmount = sumChannel(rows, 'pendingReturnAmount');
  const hasUnknown =
    rows.some(
      row =>
        row.fundingStatus !== 'AVAILABLE' &&
        row.fundingStatus !== 'PENDING_CHANNEL' &&
        row.fundingStatus !== 'RETURN_PENDING'
    ) || [wxAmount, yeepayAmount, otherAmount, pendingChannelAmount].some(amount => amount == null);
  const hasReturnPending = rows.some(
    row => row.fundingStatus === 'RETURN_PENDING' || (row.pendingReturnAmount ?? 0) > 0
  );
  const hasPending = rows.some(row => row.fundingStatus === 'PENDING_CHANNEL' || (row.pendingChannelAmount ?? 0) > 0);
  const status = hasReturnPending
    ? 'RETURN_PENDING'
    : hasPending
      ? 'PENDING_CHANNEL'
      : hasUnknown || !rows.length
        ? null
        : 'AVAILABLE';
  return {
    wxAmount,
    yeepayAmount,
    yeepayConfirmedAmount,
    otherAmount,
    pendingChannelAmount,
    pendingReturnAmount,
    hasPending,
    hasReturnPending,
    hasUnknown,
    status
  };
}
