package com.wuling.promotion;

import com.wuling.common.api.PageResult;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.wuling.promotion.PromotionIdentityService.bad;
import static com.wuling.promotion.PromotionIdentityService.first;
import static com.wuling.promotion.PromotionIdentityService.map;

@Service
public class PromotionPurchaseService {
    private final JdbcTemplate jdbc;
    private final PromotionIdentityService identities;

    public PromotionPurchaseService(JdbcTemplate jdbc, PromotionIdentityService identities) {
        this.jdbc = jdbc;
        this.identities = identities;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> upgrade(long userId,String target,String channel,String requestId) {
        if(target==null || !PromotionRule.LEVELS.contains(target) || "TOURIST".equals(target)) throw bad("推广等级无效");
        if(requestId==null || requestId.isBlank()) requestId=UUID.randomUUID().toString();
        if(requestId.length()>64) throw bad("请求标识长度无效");
        String payChannel=channel==null||channel.isBlank()?"WECHAT":channel.trim().toUpperCase(Locale.ROOT);
        if (!List.of("WX","WECHAT","WXPAY","WX_PAY","YEEPAY","YEEPAY_WECHAT").contains(payChannel))
            throw bad("当前推广等级仅支持小程序支付");
        identities.lockState();
        var user=identities.lockUser(userId);
        var previousRequest=first(jdbc.queryForList("SELECT * FROM promotion_purchase WHERE user_id=? AND client_request_id=?",
                userId,requestId));
        if (previousRequest!=null) {
            if(!target.equals(previousRequest.get("target_level"))) throw bad("该请求已用于其他等级订单");
            return view(previousRequest);
        }
        String previous=PromotionIdentityService.levelOf(user);
        if (PromotionRule.LEVELS.indexOf(target)<=PromotionRule.LEVELS.indexOf(previous))
            throw bad("仅可开通或升级至更高的推广等级");
        if(first(jdbc.queryForList("SELECT order_no FROM promotion_purchase WHERE user_id=? AND pay_status='REFUNDING'",String.class,userId))!=null)
            throw bad("推广等级退款处理中，暂不能开通新等级");
        Map<String,Object> pending=first(jdbc.queryForList("SELECT * FROM promotion_purchase WHERE user_id=? AND pay_status='UNPAID' LIMIT 1",
                userId));
        if(pending!=null) {
            if(target.equals(pending.get("target_level")) && previous.equals(pending.get("previous_level"))) return view(pending);
            throw bad("存在待支付的推广等级订单，请先完成该订单");
        }
        var rules=identities.rules();
        long amount=rules.get(target).price()-rules.get(previous).price();
        if(amount<=0) throw bad("升级金额配置无效");
        String orderNo="PR"+UUID.randomUUID().toString().replace("-","").substring(0,26).toUpperCase(Locale.ROOT);
        jdbc.update("INSERT INTO promotion_purchase(order_no,user_id,client_request_id,previous_level,target_level,amount,pay_channel) "
                        + "VALUES(?,?,?,?,?,?,?)",orderNo,userId,requestId,previous,target,amount,payChannel);
        return order(orderNo,userId);
    }

    public Map<String,Object> order(String orderNo,Long userId) {
        Map<String,Object> row=read(orderNo,false);
        if(userId!=null && !Objects.equals(userId,userId(row))) throw new BusinessException(ResultCode.FORBIDDEN,"无权查看该订单");
        return view(row);
    }

    public PageResult<Map<String,Object>> orders(long userId,long current,long size) {
        identities.requireActiveUser(userId);
        var raw=identities.page("SELECT * FROM promotion_purchase WHERE user_id=?",
                "create_time DESC,order_no DESC",current,size,List.of(userId));
        return PageResult.of(raw.getRecords().stream().map(this::view).toList(),raw.getCurrent(),raw.getSize(),raw.getTotal());
    }

    public PageResult<Map<String,Object>> adminOrders(long current,long size,String search) {
        String sql="SELECT p.*,u.nick_name AS nickName,u.phone FROM promotion_purchase p "
                +"JOIN app_user u ON u.id=p.user_id WHERE 1=1";
        List<Object> args=new ArrayList<>();
        if(search!=null&&!search.isBlank()) {
            String q=search.trim(),like="%"+q+"%";
            sql+=" AND (p.order_no LIKE ? OR CAST(p.user_id AS CHAR)=? OR u.nick_name LIKE ? OR u.phone LIKE ?)";
            args.addAll(List.of(like,q,like,like));
        }
        var raw=identities.page(sql,"p.create_time DESC,p.order_no DESC",current,size,args);
        return PageResult.of(raw.getRecords().stream().map(this::view).toList(),raw.getCurrent(),raw.getSize(),raw.getTotal());
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> markPaid(String orderNo,String transactionId,long amount,String channel) {
        if(transactionId==null||transactionId.isBlank()||transactionId.length()>128) throw bad("付款流水号无效");
        String actualChannel=switch(channel==null?"":channel.trim().toUpperCase(Locale.ROOT)) {
            case "WX","WECHAT","WXPAY","WX_PAY" -> "WXPAY";
            case "YEEPAY","YEEPAY_WECHAT" -> "YEEPAY";
            default -> throw bad("付款渠道无效");
        };
        identities.lockState();
        // Read and lock the user before locking the purchase row (same order as upgrade).
        long userId=userId(read(orderNo,false));
        var user=lockPurchaseUser(userId);
        Map<String,Object> order=read(orderNo,true);
        if(amount!=amount(order)) throw bad("付款金额与等级订单不一致");
        String status=(String)order.get("pay_status");
        if(List.of("PAID","REFUNDED","REFUNDING").contains(status)) {
            if(!Objects.equals(transactionId,order.get("transaction_id"))) throw bad("支付订单流水不一致");
            // A verified replay for the original transaction can correct earlier checkout-channel labels.
            if(!actualChannel.equals(order.get("pay_channel"))) {
                jdbc.update("UPDATE promotion_purchase SET pay_channel=? WHERE order_no=?",actualChannel,orderNo);
                return view(read(orderNo,false));
            }
            return view(order);
        }
        // A verified gateway payment is the financial fact. If a close callback
        // races with it, record the payment; do not leave real money unaccounted.
        if(!List.of("UNPAID","CANCELLED").contains(status)) throw bad("订单状态不能支付");
        String level=PromotionIdentityService.levelOf(user);
        String target=(String)order.get("target_level");
        // Always record verified payment; administrative elevation must never be downgraded by delayed callback.
        jdbc.update("UPDATE promotion_purchase SET pay_status='PAID',transaction_id=?,pay_channel=?,paid_at=NOW() WHERE order_no=?",
                transactionId,actualChannel,orderNo);
        if(!"CANCELLED".equals(status) && PromotionRule.LEVELS.indexOf(target)>PromotionRule.LEVELS.indexOf(level)
                && PromotionRule.LEVELS.indexOf(level)>=PromotionRule.LEVELS.indexOf((String)order.get("previous_level")))
            changeLevel(userId,level,target,"PURCHASE",orderNo,"payment",null);
        return view(read(orderNo,false));
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> cancel(String orderNo) {
        identities.lockState();
        lockPurchaseUser(userId(read(orderNo,false)));
        var row=read(orderNo,true);
        if("CANCELLED".equals(row.get("pay_status"))) return view(row);
        if(!"UNPAID".equals(row.get("pay_status"))) throw bad("仅可取消未付款的等级订单");
        jdbc.update("UPDATE promotion_purchase SET pay_status='CANCELLED' WHERE order_no=?",orderNo);
        return view(read(orderNo,false));
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> markRefunding(String orderNo,String refundNo,long amount) {
        requireRefundNo(refundNo);
        identities.lockState();
        lockPurchaseUser(userId(read(orderNo,false)));
        var row=read(orderNo,true);
        if(amount!=amount(row)) throw bad("推广等级开通费仅支持整单退款");
        if("REFUNDING".equals(row.get("pay_status")) || "REFUNDED".equals(row.get("pay_status"))) {
            if(!refundNo.equals(row.get("refund_no"))) throw bad("退款流水号与原申请不一致");
            return view(row);
        }
        if(!refundable(row)) throw bad("当前等级订单不可退款");
        jdbc.update("UPDATE promotion_purchase SET pay_status='REFUNDING',refund_no=? WHERE order_no=?",refundNo,orderNo);
        return view(read(orderNo,false));
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> markRefundFailed(String orderNo,String refundNo) {
        requireRefundNo(refundNo);
        identities.lockState();
        lockPurchaseUser(userId(read(orderNo,false)));
        var row=read(orderNo,true);
        if("REFUNDING".equals(row.get("pay_status")) && refundNo.equals(row.get("refund_no"))) {
            jdbc.update("UPDATE promotion_purchase SET pay_status='PAID' WHERE order_no=?",orderNo);
        }
        return view(read(orderNo,false));
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> markRefunded(String orderNo,String refundNo,long amount) {
        requireRefundNo(refundNo);
        identities.lockState();
        long userId=userId(read(orderNo,false));
        var user=lockPurchaseUser(userId);
        var order=read(orderNo,true);
        if(amount!=amount(order)) throw bad("推广等级开通费仅支持整单退款");
        if("REFUNDED".equals(order.get("pay_status"))) {
            if(!refundNo.equals(order.get("refund_no"))) throw bad("退款流水号与原退款记录不一致");
            return view(order);
        }
        if(!List.of("PAID","REFUNDING").contains(order.get("pay_status"))) throw bad("订单未支付");
        if("REFUNDING".equals(order.get("pay_status")) && !refundNo.equals(order.get("refund_no")))
            throw bad("退款流水号与原申请不一致");
        String current=PromotionIdentityService.levelOf(user);
        String previous=(String)order.get("previous_level");
        // The provider already refunded the money before this verified callback. Always save
        // the refund, even if an administrator changed the level during its processing.
        boolean restore=ownsCurrentLevel(order);
        jdbc.update("UPDATE promotion_purchase SET pay_status='REFUNDED',refund_no=?,refunded_at=NOW() WHERE order_no=?",
                refundNo,orderNo);
        if(restore) changeLevel(userId,current,previous,"REFUND",orderNo,"payment",null);
        return view(read(orderNo,false));
    }

    @Transactional(rollbackFor = Exception.class)
    public void adminLevel(long userId,String target,String reason,String operator) {
        if(target==null || !PromotionRule.LEVELS.contains(target)) throw bad("推广等级无效");
        PromotionIdentityService.requireReason(reason);
        identities.lockState();
        var user=identities.lockUser(userId);
        String previous=PromotionIdentityService.levelOf(user);
        if(!target.equals(previous) && first(jdbc.queryForList("SELECT order_no FROM promotion_purchase WHERE user_id=? "
                +"AND pay_status IN ('UNPAID','REFUNDING') LIMIT 1",String.class,userId))!=null)
            throw bad("存在待付款或退款中的等级订单，请先处理后再修改等级");
        if(!target.equals(previous)) changeLevel(userId,previous,target,"ADMIN",null,operator,reason.trim());
    }

    private void changeLevel(long userId,String previous,String target,String source,String orderNo,String operator,String reason) {
        jdbc.update("UPDATE app_user SET promoter_level=? WHERE id=?",target,userId);
        jdbc.update("INSERT INTO promotion_level_log(user_id,old_level,new_level,source,order_no,operator,reason) VALUES(?,?,?,?,?,?,?)",
                userId,previous,target,source,orderNo,operator,reason);
    }

    private Map<String,Object> read(String orderNo,boolean lock) {
        var row=first(jdbc.queryForList("SELECT * FROM promotion_purchase WHERE order_no=?"+(lock?" FOR UPDATE":""),orderNo));
        if(row==null) throw new BusinessException(ResultCode.NOT_FOUND,"推广等级订单不存在");
        return row;
    }

    private Map<String,Object> view(Map<String,Object> row) {
        return map("orderNo",row.get("order_no"),"userId",userId(row),"amount",amount(row),
                "payStatus",row.get("pay_status"),"level",row.get("target_level"),"previousLevel",row.get("previous_level"),
                "targetLevel",row.get("target_level"),"payChannel",row.get("pay_channel"),"transactionId",row.get("transaction_id"),
                "refundable",refundable(row),"createTime",row.get("create_time"),"paidAt",row.get("paid_at"),"refundNo",row.get("refund_no"),
                "refundedAt",row.get("refunded_at"),"nickName",row.get("nickName"),"phone",row.get("phone"));
    }

    private boolean refundable(Map<String,Object> row) {
        if(!"PAID".equals(row.get("pay_status"))) return false;
        Long change=jdbc.queryForObject("SELECT COUNT(*) FROM promotion_level_log WHERE source='PURCHASE' AND order_no=?",
                Long.class,row.get("order_no"));
        if(change!=null && change==0)return true;
        return first(jdbc.queryForList("SELECT order_no FROM promotion_purchase WHERE user_id=? AND pay_status='UNPAID' LIMIT 1",
                String.class,userId(row)))==null && ownsCurrentLevel(row);
    }

    private boolean ownsCurrentLevel(Map<String,Object> row) {
        var user=first(jdbc.queryForList("SELECT promoter_level FROM app_user WHERE id=?",userId(row)));
        if(user==null || !row.get("target_level").equals(PromotionIdentityService.levelOf(user))) return false;
        // The newest level change may be a refund restoring the previous paid purchase's entitlement.
        var latest=first(jdbc.queryForList("SELECT source,order_no FROM promotion_level_log WHERE user_id=? "
                + "ORDER BY id DESC LIMIT 1",userId(row)));
        if(latest==null || "ADMIN".equals(latest.get("source"))) return false;
        var paid=first(jdbc.queryForList("SELECT p.order_no FROM promotion_purchase p JOIN promotion_level_log l ON l.order_no=p.order_no "
                + "AND l.source='PURCHASE' WHERE p.user_id=? AND p.pay_status IN ('PAID','REFUNDING') ORDER BY l.id DESC LIMIT 1",userId(row)));
        return paid!=null && row.get("order_no").equals(paid.get("order_no"));
    }

    private Map<String,Object> lockPurchaseUser(long userId) {
        var row=first(jdbc.queryForList("SELECT promoter_level FROM app_user WHERE id=? FOR UPDATE",userId));
        if(row==null) throw new BusinessException(ResultCode.NOT_FOUND,"等级订单关联用户不存在");
        return row;
    }

    private static void requireRefundNo(String refundNo) {
        if(refundNo==null||refundNo.isBlank()||refundNo.length()>64) throw bad("退款流水号无效");
    }

    private static long userId(Map<String,Object> row){return ((Number)row.get("user_id")).longValue();}
    private static long amount(Map<String,Object> row){return ((Number)row.get("amount")).longValue();}
}
