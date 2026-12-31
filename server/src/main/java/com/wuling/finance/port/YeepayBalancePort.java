package com.wuling.finance.port;

/** 易宝余额分账及其原路退回。只有核对请求和明细后才可以返回 SUCCESS。 */
public interface YeepayBalancePort {
    boolean available();

    default boolean returnAvailable() { return available(); }

    Result apply(Request request);

    Result query(Request request);

    record Request(String requestNo, String parentMerchantNo, String merchantNo, String receiverNo,
                   long amountFen, String originalRequestNo, String originalChannelNo, String originalDetailNo) {
        public boolean isReturn() { return originalRequestNo != null && !originalRequestNo.isBlank(); }
    }

    /** UNAVAILABLE 仅表示确认没有提交；NOT_FOUND 仅由查单明确证明记录不存在。 */
    record Result(String status, String channelNo, String detailNo, String error, Long debitFen, Long creditFen, Long feeFen) {
        public Result(String status, String channelNo, String detailNo, String error) { this(status, channelNo, detailNo, error, null, null, null); }
        public static Result unavailable(String reason) { return new Result("UNAVAILABLE", null, null, reason); }
        public static Result processing(String reason) { return new Result("PROCESSING", null, null, reason); }
    }
}
