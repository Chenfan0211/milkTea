package com.wuling.subject.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 「用户是否为某门店主体的有效经营者」判定。
 *
 * <p><b>为什么需要独立服务</b>：该判定是门店侧所有数据接口的越权防线
 * （核销、门店选品、门店设备与冲泡记录）。历史实现写在
 * {@code InternalQueryController#storeOperatorCheck} 里，只有内部接口能用；
 * 一旦 app 侧接口自行复制这段 SQL，两边口径就会漂移，
 * 出现「内部接口说有权、app 接口说无权」这类难排查的问题。
 * 因此把它收敛到本服务，内部接口与 app 接口共用同一份判定。
 *
 * <p><b>口径</b>：满足其一即视为有权经营：
 * <ol>
 *   <li>{@code user_role_grant} 中存在 (user_id, role_code=STORE, subject_id, status=active) 记录；</li>
 *   <li>{@code app_user.bound_subject_id = subjectId} 且 {@code business_role = 'store'}。</li>
 * </ol>
 * 第 2 条对 {@code business_role} 用 {@code UPPER} 归一，兼容历史小写存量
 * （见 V72 迁移与 BusinessRoleCaseMigrationTest）。
 * 与小程序 {@code /api/v1/app/roles/mine} 的判定口径保持一致。
 *
 * <p><b>失败口径</b>：参数缺失返回 false；查询异常直接抛出，
 * 让请求以失败结束而不是被误判为有权/无权。
 * 无论哪种情况都不会把他人门店的数据放出去。
 */
@Service
public class StoreOperatorService {

    /**
     * user_role_grant 与 app_user 归属 user-service，server 模块不依赖其 Java 实体，
     * 跨模块读表统一走 JdbcTemplate（与 AppRoleController 的做法一致）。
     */
    private final JdbcTemplate jdbcTemplate;

    public StoreOperatorService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 当前用户是否有权经营该门店主体。
     *
     * @param userId    小程序用户 ID（取自 JWT）
     * @param subjectId 门店主体 ID（biz_subject.id）
     * @return true=有权经营
     */
    public boolean canOperate(Long userId, Long subjectId) {
        if (userId == null || subjectId == null) {
            return false;
        }
        // 1) 授权表：显式授予且已生效
        // role_code / status 用 UPPER 归一：与 AppRoleController#mine 的 equalsIgnoreCase 口径一致。
        // 若此处精确匹配，历史小写存量会导致「小程序看得到门店角色、接口却判定无权」。
        Long granted = jdbcTemplate.queryForObject(
                "select count(*) from user_role_grant "
                        + "where user_id = ? and UPPER(role_code) = 'STORE' and subject_id = ? "
                        + "and UPPER(status) = 'ACTIVE' and deleted = 0",
                Long.class, userId, subjectId);
        if (granted != null && granted > 0) {
            return true;
        }
        // 2) 当前绑定主体：business_role=STORE（UPPER 归一，兼容历史小写存量）且绑定到该门店
        Long bound = jdbcTemplate.queryForObject(
                "select count(*) from app_user "
                        + "where id = ? and bound_subject_id = ? and UPPER(business_role) = 'STORE' and deleted = 0",
                Long.class, userId, subjectId);
        return bound != null && bound > 0;
    }

    /**
     * 只有入驻和结算卡等支付资料入口使用此校验。PROMOTER 依据唯一个人收益主体映射授权，
     * 不扩展 canOperate 对门店核销、门店设备等经营权限的判断。
     */
    public boolean canOperatePaymentSubject(Long userId, Long subjectId) {
        if (userId == null || subjectId == null) return false;
        java.util.List<String> roles = jdbcTemplate.queryForList("select upper(subject_type) from biz_subject where id=? and deleted=0",String.class,subjectId);
        return roles.size() == 1 && canWithdraw(userId,subjectId,roles.get(0));
    }

    /** 提现须由有效的收款主体所有人或该主体的有效授权人申请。 */
    public boolean canWithdraw(Long userId, Long subjectId, String role) {
        if (userId == null || subjectId == null || role == null || !java.util.Set.of(
                "STORE", "INVESTOR", "CHANNEL", "SUPPLIER", "LEADER", "PROMOTER").contains(role)) return false;
        Long count = jdbcTemplate.queryForObject("select count(*) from biz_subject s join app_user u on u.id=? "
                + "where s.id=? and s.deleted=0 and upper(s.status)='ACTIVE' and upper(s.subject_type)=? "
                + "and u.deleted=0 and u.status=1 and ((?='PROMOTER' and exists "
                + "(select 1 from promotion_subject p where p.subject_id=s.id and p.user_id=u.id)) or "
                + "(?<>'PROMOTER' and (s.bound_user_id=u.id or (s.bound_user_id is null and "
                + "((u.bound_subject_id=s.id and upper(u.business_role)=?) or exists "
                + "(select 1 from user_role_grant g where g.user_id=u.id and g.subject_id=s.id "
                + "and upper(g.role_code)=? and upper(g.status)='ACTIVE' and g.deleted=0))))))",
                Long.class, userId, subjectId, role, role, role, role, role);
        return count != null && count > 0;
    }
}
