package com.wuling.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wuling.trade.entity.Refund;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.util.List;
import java.util.Map;

public interface RefundMapper extends BaseMapper<Refund> {
    @Insert("INSERT INTO refund_dispatch_history(refund_no,refund_id,order_no,channel,payer_merchant_no,amount,original_amount,third_refund_no,dispatch_state,dispatch_error,dispatch_detail_json) "
            + "SELECT refund_no,id,order_no,#{channel},#{merchant},amount,original_amount,third_refund_no,dispatch_state,dispatch_error,dispatch_detail_json FROM refund "
            + "WHERE id=#{id} AND refund_no=#{refundNo} AND status='FAILED' AND dispatch_state='VERIFIED_FAILED' AND deleted=0")
    int archiveVerifiedAttempt(@Param("id")Long id,@Param("refundNo")String refundNo,@Param("channel")String channel,@Param("merchant")String merchant);

    @Select("SELECT * FROM refund_dispatch_history WHERE refund_no=#{refundNo}")
    Map<String,Object> archivedAttempt(@Param("refundNo")String refundNo);

    @Update("UPDATE refund_dispatch_history SET review_status='CONFLICT',last_checked_at=current_timestamp WHERE refund_no=#{refundNo}")
    int markArchivedConflict(@Param("refundNo")String refundNo);

    @Update("UPDATE refund_dispatch_history SET last_checked_at=current_timestamp WHERE refund_no=#{refundNo}")
    int touchArchivedAttempt(@Param("refundNo")String refundNo);

    @Select("SELECT refund_no FROM refund_dispatch_history WHERE review_status='ARCHIVED' AND (last_checked_at IS NULL OR last_checked_at<#{cutoff}) "
            + "ORDER BY COALESCE(last_checked_at,archived_at),refund_no LIMIT 50")
    java.util.List<String> selectArchivedDue(@Param("cutoff")java.time.LocalDateTime cutoff);

    @Select("SELECT COUNT(*) FROM refund_dispatch_history WHERE order_no=#{orderNo} AND review_status='CONFLICT'")
    long countArchivedConflicts(@Param("orderNo")String orderNo);

    @Select("SELECT payload FROM event_outbox WHERE aggregate_type='ORDER' AND aggregate_id=#{orderNo} "
            + "AND event_type='ORDER_REFUNDED' AND routing_key=#{routingKey} FOR UPDATE")
    List<String> refundEventPayloads(@Param("orderNo") String orderNo, @Param("routingKey") String routingKey);
}
