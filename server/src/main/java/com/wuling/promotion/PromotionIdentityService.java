package com.wuling.promotion;

import com.wuling.common.api.PageResult;
import com.wuling.common.api.ResultCode;
import com.wuling.common.exception.BusinessException;
import com.wuling.common.mq.event.MallPromotionSnapshot;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

@Service
public class PromotionIdentityService {
    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private final LegacyFanInheritance legacy;

    public PromotionIdentityService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.legacy = new LegacyFanInheritance(jdbc);
    }

    record RuleState(long version, int platformMinBps) {}

    RuleState state() {
        return jdbc.queryForObject("SELECT rule_version,platform_min_bps FROM promotion_rule_state WHERE id=1",
                (rs, rowNum) -> new RuleState(rs.getLong(1), rs.getInt(2)));
    }

    // All graph mutations share this row lock. Opposite edges cannot pass cycle checks concurrently.
    RuleState lockState() {
        return jdbc.queryForObject("SELECT rule_version,platform_min_bps FROM promotion_rule_state WHERE id=1 FOR UPDATE",
                (rs, rowNum) -> new RuleState(rs.getLong(1), rs.getInt(2)));
    }

    Map<String, PromotionRule> rules() {
        return readRules("FROM promotion_rule ORDER BY identity");
    }

    private Map<String, PromotionRule> readRules(String from,Object... args) {
        Map<String, PromotionRule> result = new LinkedHashMap<>();
        jdbc.query("SELECT identity,name,first_rate_bps,repeat_rate_bps,region_reward,dividend_rate_bps,price,discount_bps "
                        + from,
                rs -> { result.put(rs.getString("identity"), new PromotionRule(rs.getString("identity"),
                        rs.getString("name"),rs.getInt("first_rate_bps"),rs.getInt("repeat_rate_bps"),
                        rs.getLong("region_reward"),rs.getInt("dividend_rate_bps"),rs.getLong("price"),rs.getInt("discount_bps"))); },args);
        return result;
    }

    List<Map<String,Object>> tiers(String current, Map<String, PromotionRule> rules) {
        PromotionRule currentRule = rules.get(current);
        long price = currentRule == null ? 0 : currentRule.price();
        return PromotionRule.LEVELS.stream().map(level -> {
            PromotionRule rule = rules.get(level);
            return map("level",level,"name",rule.name(),"price",rule.price(),"discountBps",rule.discountBps(),
                    "upgradeAmount", Math.max(0,rule.price()-price),"firstRateBps",rule.firstRateBps(),
                    "repeatRateBps",rule.repeatRateBps(),"dividendRateBps",rule.dividendRateBps(),"regionReward",rule.regionReward());
        }).toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> profile(long userId) {
        Long inheritedParent = inheritLegacyIfNeeded(userId);
        Map<String,Object> user = lockUser(userId);
        String inviteCode = ensureInvite(userId, user);
        String level = levelOf(user);
        Map<String,PromotionRule> rules = rules();
        LocalDate today = LocalDate.now(SHANGHAI);
        String fanCountSql = "SELECT COUNT(*) FROM user_fan_relation f JOIN app_user u ON u.id=f.fan_user_id AND u.deleted=0 WHERE f.parent_user_id=?";
        Long count = jdbc.queryForObject(fanCountSql, Long.class,userId);
        Long todayCount = jdbc.queryForObject(fanCountSql+" AND f.bound_at>=? AND f.bound_at<?",
                Long.class,userId,today.atStartOfDay(),today.plusDays(1).atStartOfDay());
        Map<String,Object> pending=first(jdbc.queryForList("SELECT order_no AS orderNo,amount,pay_status AS payStatus,"
                + "target_level AS level,previous_level AS previousLevel,pay_channel AS payChannel "
                + "FROM promotion_purchase WHERE user_id=? AND pay_status='UNPAID' ORDER BY create_time LIMIT 1",userId));
        List<PromotionRule> active=identities(userId,user,rules);
        var resolved=PromotionRule.resolve(active,rules.get("NONE"));
        return map("userId",userId,"inviteCode",inviteCode,"promoterLevel",level,"levelName",rules.get(level).name(),
                "parentUserId",inheritedParent == null ? parent(userId) : inheritedParent,"fanCount",count,"todayCount",todayCount,
                "tiers",tiers(level,rules),"ownerSubjectId",subjectId(userId),"pendingOrder",pending,
                "identities",active.stream().map(rule->map("identity",rule.identity(),"name",rule.name())).toList(),
                "firstRateBps",resolved.first().firstRateBps(),"repeatRateBps",resolved.repeat().repeatRateBps(),
                "regionReward",resolved.regionalReward(),"dividendTier",resolved.dividend().identity(),
                "dividendRateBps",resolved.dividend().dividendRateBps());
    }

    public PageResult<Map<String,Object>> fans(long userId, long current, long size) {
        requireActiveUser(userId);
        return page("SELECT f.fan_user_id AS fanUserId,u.nick_name AS nickName,u.avatar,f.bound_at AS bindTime,"
                        + "u.promoter_level AS promoterLevel FROM user_fan_relation f JOIN app_user u ON u.id=f.fan_user_id "
                        + "WHERE f.parent_user_id=? AND u.deleted=0", "f.bound_at DESC,f.fan_user_id",current,size,List.of(userId));
    }

    private static final class HistoricalAttributionCycleException extends BusinessException {
        HistoricalAttributionCycleException() {
            super(ResultCode.BAD_REQUEST,"历史邀请归属待运营核查，暂不能绑定其他邀请人");
        }
    }

    @Transactional(rollbackFor = Exception.class, noRollbackFor = HistoricalAttributionCycleException.class)
    public Map<String,Object> bind(long userId,String inviteCode) {
        if (inviteCode == null || inviteCode.isBlank()) throw bad("邀请码不能为空");
        lockState();
        lockUser(userId);
        // First binding is permanent even if the owner is later disabled.
        if (parent(userId) != null) return profile(userId);
        var inherited = legacy.inheritIfNeeded(userId);
        if (inherited.parentId() != null) return profile(userId);
        if (inherited.cycle()) throw new HistoricalAttributionCycleException();
        List<Long> ids = jdbc.queryForList("SELECT id FROM app_user WHERE invite_code=? AND deleted=0 AND status=1",
                Long.class,inviteCode.trim().toUpperCase(Locale.ROOT));
        if (ids.isEmpty()) throw bad("邀请码无效或邀请人已停用");
        if (legacy.hasProspectiveCycle(userId,ids.get(0))) throw bad("归属关系不能自绑或形成循环");
        saveBinding(userId,ids.get(0),"SHARE","user:"+userId,null);
        return profile(userId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void rebind(long userId,long parentId,String reason,String operator) {
        requireReason(reason);
        lockState();
        lockUser(userId);
        requireActiveUser(parentId);
        // Preserve an effective historical owner as the previous owner in the correction audit.
        legacy.inheritIfNeeded(userId);
        if (legacy.hasProspectiveCycle(userId,parentId)) throw bad("归属关系不能自绑或形成循环");
        saveBinding(userId,parentId,"ADMIN",operator,reason.trim());
    }

    private void saveBinding(long userId,long parentId,String source,String operator,String reason) {
        Set<Long> visited = new HashSet<>();
        Long cursor = parentId;
        while (cursor != null) {
            if (cursor == userId || !visited.add(cursor)) throw bad("归属关系不能自绑或形成循环");
            cursor = parent(cursor);
        }
        Long previous = parent(userId);
        if (Objects.equals(previous,parentId)) return;
        jdbc.update("INSERT INTO user_fan_relation(fan_user_id,parent_user_id,binding_source,bound_at) VALUES(?,?,?,NOW()) "
                        + "ON DUPLICATE KEY UPDATE parent_user_id=VALUES(parent_user_id),binding_source=VALUES(binding_source),bound_at=NOW()",
                userId,parentId,source);
        jdbc.update("INSERT INTO user_fan_relation_log(fan_user_id,old_parent_user_id,parent_user_id,binding_source,operator,reason) VALUES(?,?,?,?,?,?)",
                userId,previous,parentId,source,operator,reason);
    }

    Long parent(long userId) {
        return first(jdbc.queryForList("SELECT parent_user_id FROM user_fan_relation WHERE fan_user_id=?",Long.class,userId));
    }

    private Long inheritLegacyIfNeeded(long userId) {
        Long existing = parent(userId);
        if (existing != null || !legacy.hasCandidates(userId)) return existing;
        // Lock in the same order as bind/rebind. New legacy invitations can appear after migration.
        lockState();
        lockUser(userId);
        return legacy.inheritIfNeeded(userId).parentId();
    }

    Map<String,Object> lockUser(long userId) {
        List<Map<String,Object>> list = jdbc.queryForList("SELECT id,invite_code,promoter_level FROM app_user "
                + "WHERE id=? AND deleted=0 AND status=1 FOR UPDATE",userId);
        if (list.isEmpty()) throw new BusinessException(ResultCode.NOT_FOUND,"用户不存在或已停用");
        return list.get(0);
    }

    void requireActiveUser(long userId) {
        if (activeUser(userId)==null) throw new BusinessException(ResultCode.NOT_FOUND,"用户不存在或已停用");
    }

    Map<String,Object> activeUser(long userId) {
        return first(jdbc.queryForList("SELECT id,invite_code,promoter_level FROM app_user WHERE id=? AND deleted=0 AND status=1",userId));
    }

    private String ensureInvite(long userId,Map<String,Object> user) {
        String existing = Objects.toString(user.get("invite_code"),"");
        if (!existing.isEmpty()) return existing;
        for (int tries=0; tries<5; tries++) {
            String invite = UUID.randomUUID().toString().replace("-","").substring(0,20).toUpperCase(Locale.ROOT);
            try {
                jdbc.update("UPDATE app_user SET invite_code=? WHERE id=?",invite,userId);
                return invite;
            } catch (DuplicateKeyException ignored) {
                // A unique random invitation code collision is retried inside the user lock.
            }
        }
        throw new BusinessException(ResultCode.ERROR,"生成邀请码失败，请重试");
    }

    static String levelOf(Map<String,Object> user) {
        String level = Objects.toString(user.get("promoter_level"),"TOURIST");
        return PromotionRule.LEVELS.contains(level) ? level : "TOURIST";
    }

    public PageResult<Map<String,Object>> users(long current,long size,String search) {
        List<Object> params = new ArrayList<>();
        String where = " WHERE u.deleted=0 AND u.status=1" + searchUsers(search,"u",params);
        var result = page("SELECT u.id AS userId,u.nick_name AS nickName,u.phone,u.promoter_level AS promoterLevel,"
                + "u.invite_code AS inviteCode,p.subject_id AS ownerSubjectId FROM app_user u "
                + "LEFT JOIN promotion_subject p ON p.user_id=u.id"+where,
                "u.id DESC",current,size,params);
        result.getRecords().forEach(row -> {
            long user = ((Number) row.get("userId")).longValue();
            row.put("partnerTiers",partnerTiers(user));
            row.put("storeTiers",storeTiers(user));
        });
        return result;
    }

    public PageResult<Map<String,Object>> adminFans(long current,long size,String search) {
        List<Object> params = new ArrayList<>();
        String where = " WHERE u.deleted=0" + searchUsers(search,"u",params);
        return page("SELECT f.fan_user_id AS fanUserId,f.parent_user_id AS parentUserId,u.nick_name AS fanNickName,"
                        + "p.nick_name AS parentNickName,f.bound_at AS bindTime,f.binding_source AS source "
                        + "FROM user_fan_relation f JOIN app_user u ON u.id=f.fan_user_id "
                        + "JOIN app_user p ON p.id=f.parent_user_id"+where,
                "f.bound_at DESC,f.fan_user_id",current,size,params);
    }

    public PageResult<Map<String,Object>> fanLogs(long fanUserId,long current,long size) {
        return page("SELECT f.fan_user_id AS fanUserId,f.old_parent_user_id AS oldParentUserId,"
                + "f.parent_user_id AS parentUserId,f.binding_source AS source,f.operator,f.reason,f.create_time AS createTime "
                + "FROM user_fan_relation_log f WHERE f.fan_user_id=?",
                "f.id DESC",current,size,List.of(fanUserId));
    }

    public PageResult<Map<String,Object>> levelLogs(long userId,long current,long size) {
        return page("SELECT l.user_id AS userId,l.old_level AS oldLevel,l.new_level AS newLevel,l.source,l.order_no AS orderNo,"
                +"l.operator,l.reason,l.create_time AS createTime FROM promotion_level_log l WHERE l.user_id=?",
                "l.id DESC",current,size,List.of(userId));
    }

    public PageResult<Map<String,Object>> stores(long current,long size,String search) {
        List<Object> params = new ArrayList<>();
        String where = " WHERE s.subject_type='STORE' AND s.deleted=0 AND s.status='active'";
        if (search!=null && !search.isBlank()) {
            String like="%"+search.trim()+"%";
            where += " AND (s.name LIKE ? OR s.code LIKE ? OR CAST(s.id AS CHAR)=?)";
            params.addAll(List.of(like,like,search.trim()));
        }
        return page("SELECT s.id AS subjectId,s.name,s.bound_user_id AS boundUserId,COALESCE(t.identity,'NONE') AS identity "
                + "FROM biz_subject s LEFT JOIN promotion_store_tier t ON t.subject_id=s.id"+where,
                "s.id DESC",current,size,params);
    }

    public PageResult<Map<String,Object>> partners(long current,long size,String search) {
        List<Object> params = new ArrayList<>();
        var result = page("SELECT u.id AS userId,u.nick_name AS nickName,u.phone FROM app_user u "
                        + "WHERE u.deleted=0 AND u.status=1"+searchUsers(search,"u",params),
                "u.id DESC",current,size,params);
        result.getRecords().forEach(row->row.put("identities",partnerTiers(((Number)row.get("userId")).longValue())));
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public void setStoreTier(long subjectId,String identity) {
        setStoreTier(subjectId,identity,"system");
    }

    @Transactional(rollbackFor = Exception.class)
    public void setStoreTier(long subjectId,String identity,String operator) {
        if(identity==null || (!"NONE".equals(identity) && !PromotionRule.STORES.contains(identity))) throw bad("门店档位无效");
        lockState();
        if(first(jdbc.queryForList("SELECT id FROM biz_subject WHERE id=? AND subject_type='STORE' AND deleted=0 AND status='active'",
                Long.class,subjectId))==null) throw bad("门店不可用");
        String old=Objects.toString(first(jdbc.queryForList("SELECT identity FROM promotion_store_tier WHERE subject_id=?",
                String.class,subjectId)),"NONE");
        if(identity.equals(old)) return;
        if ("NONE".equals(identity)) jdbc.update("DELETE FROM promotion_store_tier WHERE subject_id=?",subjectId);
        else jdbc.update("INSERT INTO promotion_store_tier(subject_id,identity) VALUES(?,?) ON DUPLICATE KEY UPDATE identity=VALUES(identity)",
                subjectId,identity);
        auditIdentity(subjectId,"STORE",old,identity,operator);
    }

    @Transactional(rollbackFor = Exception.class)
    public void setPartnerTiers(long userId,List<String> identities) {
        setPartnerTiers(userId,identities,"system");
    }

    @Transactional(rollbackFor = Exception.class)
    public void setPartnerTiers(long userId,List<String> identities,String operator) {
        if (identities==null || identities.stream().anyMatch(identity -> identity==null || !PromotionRule.PARTNERS.contains(identity))) throw bad("合伙人档位无效");
        lockState();
        lockUser(userId);
        List<String> old=partnerTiers(userId);
        List<String> next=identities.stream().distinct().sorted().toList();
        if(old.equals(next))return;
        jdbc.update("DELETE FROM promotion_partner_tier WHERE user_id=?",userId);
        for(String identity:next) {
            jdbc.update("INSERT INTO promotion_partner_tier(user_id,identity) VALUES(?,?)",userId,identity);
        }
        auditIdentity(userId,"PARTNER",String.join(",",old),String.join(",",next),operator);
    }

    private void auditIdentity(long id,String type,String old,String next,String operator) {
        jdbc.update("INSERT INTO promotion_identity_log(owner_id,identity_type,old_value,new_value,operator) VALUES(?,?,?,?,?)",
                id,type,old,next,operator);
    }

    List<String> partnerTiers(long userId) {
        return jdbc.queryForList("SELECT identity FROM promotion_partner_tier WHERE user_id=? ORDER BY identity",String.class,userId);
    }

    List<String> storeTiers(long userId) {
        return jdbc.queryForList("SELECT DISTINCT t.identity FROM promotion_store_tier t JOIN biz_subject s ON s.id=t.subject_id "
                + "AND s.subject_type='STORE' AND s.status='active' AND s.deleted=0 "
                + "WHERE s.bound_user_id=? OR EXISTS (SELECT 1 FROM user_role_grant g WHERE g.subject_id=s.id "
                + "AND g.user_id=? AND UPPER(g.role_code)='STORE' AND g.status='active' AND g.deleted=0) ORDER BY t.identity",
                String.class,userId,userId);
    }

    private List<PromotionRule> identities(long userId,Map<String,Object> user,Map<String,PromotionRule> rules) {
        Set<String> names = new LinkedHashSet<>();
        names.add(levelOf(user));
        names.addAll(storeTiers(userId));
        names.addAll(partnerTiers(userId));
        return names.stream().map(rules::get).filter(Objects::nonNull).toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public MallPromotionSnapshot resolve(Long userId) {
        Long ownerId = userId == null ? null : inheritLegacyIfNeeded(userId);
        RuleState state = state();
        var rules = rules();
        var none = rules.get("NONE");
        Map<String,Object> buyer = userId==null?null:activeUser(userId);
        if (userId!=null && buyer==null) throw new BusinessException(ResultCode.NOT_FOUND,"用户不存在或已停用");
        int discount = buyer==null?10000:rules.get(levelOf(buyer)).discountBps();
        Map<String,Object> owner = ownerId==null?null:activeUser(ownerId);
        if(owner==null) return new MallPromotionSnapshot(null,null,0,0,0,state.platformMinBps(),state.version(),
                "NONE","NONE","NONE",discount);
        var resolved = PromotionRule.resolve(identities(ownerId,owner,rules),none);
        Long subject = ensureSubject(ownerId);
        return new MallPromotionSnapshot(ownerId,subject,resolved.first().firstRateBps(),resolved.repeat().repeatRateBps(),
                resolved.regionalReward(),state.platformMinBps(),state.version(),resolved.first().identity(),
                resolved.repeat().identity(),resolved.dividend().identity(),discount);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> dividendTier(long userId) {
        RuleState state = state();
        var rules = rules();
        Map<String,Object> user = activeUser(userId);
        if(user==null) return map("userId",userId,"subjectId",subjectId(userId),"dividendTier","NONE",
                "dividendRateBps",0,"ruleVersion",state.version());
        var selected=PromotionRule.resolve(identities(userId,user,rules),rules.get("NONE")).dividend();
        Long subject=selected.dividendRateBps()>0 ? ensureSubject(userId) : subjectId(userId);
        return map("userId",userId,"subjectId",subject,"dividendTier",selected.identity(),
                "dividendRateBps",selected.dividendRateBps(),"ruleVersion",state.version());
    }

    @Transactional(readOnly = true)
    public Map<String,Object> dividendRules() {
        RuleState state=state();
        return dividendRulesMap(state,rules());
    }

    @Transactional(readOnly = true)
    public Map<String,Object> dividendRulesAt(LocalDate day) {
        RuleState state=stateAt(day);
        return dividendRulesMap(state,readRules("FROM promotion_rule_version_item WHERE rule_version=? ORDER BY identity",state.version()));
    }

    private RuleState stateAt(LocalDate day) {
        if(day==null)throw bad("结算日期不能为空");
        return jdbc.queryForObject("SELECT rule_version,platform_min_bps FROM promotion_rule_version WHERE effective_at<? "
                        +"ORDER BY rule_version DESC LIMIT 1",
                (rs,row)->new RuleState(rs.getLong(1),rs.getInt(2)),day.plusDays(1).atStartOfDay());
    }

    private Map<String,Object> dividendRulesMap(RuleState state,Map<String,PromotionRule> rules) {
        Map<String,Integer> rates=new LinkedHashMap<>();
        rules.values().stream().filter(rule->PromotionRule.DIVIDEND_IDENTITIES.contains(rule.identity()))
                .forEach(rule->rates.put(rule.identity(),rule.dividendRateBps()));
        return map("ruleVersion",state.version(),"platformMinBps",state.platformMinBps(),"rates",rates);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> dividendTierAt(long userId,LocalDate day) {
        RuleState state=stateAt(day);
        var rules=readRules("FROM promotion_rule_version_item WHERE rule_version=? ORDER BY identity",state.version());
        Map<String,Object> user=first(jdbc.queryForList("SELECT promoter_level FROM app_user WHERE id=?",userId));
        Long subject=subjectId(userId);
        if(user==null) return map("userId",userId,"subjectId",subject,"dividendTier","NONE",
                "dividendRateBps",0,"ruleVersion",state.version());
        var cutoff=day.plusDays(1).atStartOfDay();
        String previousLevel=first(jdbc.queryForList("SELECT old_level FROM promotion_level_log WHERE user_id=? AND create_time>=? "
                        + "ORDER BY create_time,id LIMIT 1",String.class,userId,cutoff));
        String previousPartner=first(jdbc.queryForList("SELECT old_value FROM promotion_identity_log WHERE identity_type='PARTNER' "
                + "AND owner_id=? AND create_time>=? ORDER BY create_time,id LIMIT 1",String.class,userId,cutoff));
        List<String> names=new ArrayList<>();
        names.add(previousLevel==null?levelOf(user):previousLevel);
        names.addAll(previousPartner==null?partnerTiers(userId):Arrays.asList(previousPartner.split(",")));
        var selected=PromotionRule.resolve(names.stream().map(rules::get).filter(Objects::nonNull).toList(),rules.get("NONE")).dividend();
        if(subject==null&&selected.dividendRateBps()>0&&activeUser(userId)!=null)subject=ensureSubject(userId);
        return map("userId",userId,"subjectId",subject,"dividendTier",selected.identity(),
                "dividendRateBps",selected.dividendRateBps(),"ruleVersion",state.version());
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> account(long userId,boolean create) {
        requireActiveUser(userId);
        return map("userId",userId,"subjectId",create?ensureSubject(userId):subjectId(userId));
    }

    Long subjectId(long userId) {
        return first(jdbc.queryForList("SELECT subject_id FROM promotion_subject WHERE user_id=?",Long.class,userId));
    }

    private Long ensureSubject(long userId) {
        lockUser(userId);
        // Locking read observes any mapping committed while this request waited on the user row.
        Long subjectId=first(jdbc.queryForList("SELECT subject_id FROM promotion_subject WHERE user_id=? FOR UPDATE",Long.class,userId));
        if(subjectId!=null) return subjectId;
        String code="PROMOTER-"+userId;
        jdbc.update("INSERT INTO biz_subject(code,name,subject_type,status,bound_user_id) VALUES(?,?,'PROMOTER','active',?)",
                code,"推广收益-"+userId,userId);
        subjectId=jdbc.queryForObject("SELECT id FROM biz_subject WHERE code=?",Long.class,code);
        jdbc.update("INSERT INTO promotion_subject(user_id,subject_id) VALUES(?,?)",userId,subjectId);
        jdbc.update("INSERT INTO subject_account(subject_id,role_type) VALUES(?,'PROMOTER')",subjectId);
        return subjectId;
    }

    public PageResult<Map<String,Object>> adminRules(long current,long size,String search) {
        RuleState state=state();
        List<Map<String,Object>> records=rules().values().stream().filter(r -> search==null || search.isBlank()
                || r.name().contains(search.trim()) || r.identity().contains(search.trim().toUpperCase(Locale.ROOT)))
                .map(r -> ruleMap(r,state)).toList();
        long page=Math.max(1,current), limit=Math.min(Math.max(1,size),100);
        if(page>1 && page-1>records.size()/limit) return PageResult.of(List.of(),page,limit,records.size());
        int start=(int)Math.min((page-1)*limit,records.size());
        int end=(int)Math.min(start+limit,records.size());
        return PageResult.of(records.subList(start,end),page,limit,records.size());
    }

    static Map<String,Object> ruleMap(PromotionRule r,RuleState state) {
        return map("identity",r.identity(),"name",r.name(),"firstRateBps",r.firstRateBps(),"repeatRateBps",r.repeatRateBps(),
                "regionReward",r.regionReward(),"dividendRateBps",r.dividendRateBps(),"price",r.price(),
                "discountBps",r.discountBps(),"platformMinBps",state.platformMinBps(),"ruleVersion",state.version());
    }

    public PageResult<Map<String,Object>> ruleLogs(String identity,long current,long size) {
        return page("SELECT h.rule_version AS ruleVersion,h.old_value AS oldValue,h.new_value AS newValue,h.operator,"
                +"h.create_time AS createTime FROM promotion_rule_history h WHERE h.identity=?",
                "h.id DESC",current,size,List.of(identity));
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String,Object> updateRule(String identity,Map<String,Object> values,String operator) {
        RuleState state=lockState();
        var rules=rules();
        PromotionRule old=rules.get(identity);
        if(old==null) throw bad("分佣身份无效");
        int first=intValue(values,"firstRateBps",old.firstRateBps(),0,10000);
        int repeat=intValue(values,"repeatRateBps",old.repeatRateBps(),0,10000);
        long region=longValue(values,"regionReward",old.regionReward(),0,100000000);
        int dividend=intValue(values,"dividendRateBps",old.dividendRateBps(),0,10000);
        long price=longValue(values,"price",old.price(),0,100000000);
        int discount=intValue(values,"discountBps",old.discountBps(),1,10000);
        int min=intValue(values,"platformMinBps",state.platformMinBps(),500,10000);
        if ((!PromotionRule.PARTNERS.contains(identity) && region!=0)
                || (!PromotionRule.DIVIDEND_IDENTITIES.contains(identity) && dividend!=0)
                || (!PromotionRule.LEVELS.contains(identity) && (price!=0 || discount!=10000))
                || ("TOURIST".equals(identity) && (price!=0 || first!=0 || repeat!=0 || discount!=10000))
                || ("NONE".equals(identity) && (price!=0 || first!=0 || repeat!=0 || discount!=10000)))
            throw bad("该档位不支持对应奖励或价格配置");
        if (rules.values().stream().filter(r->!r.identity().equals(identity)).mapToInt(PromotionRule::dividendRateBps).sum()+dividend>10000)
            throw bad("全部分红池比例之和不可超过100%");
        var updated=new PromotionRule(identity,old.name(),first,repeat,region,dividend,price,discount);
        rules.put(identity,updated);
        long previous=-1;
        for(String level:PromotionRule.LEVELS) {
            long current=rules.get(level).price();
            if(current<=previous) throw bad("价格须随推广等级递增");
            previous=current;
        }
        if(updated.equals(old) && state.platformMinBps()==min) return ruleMap(old,state);
        long version=state.version()+1;
        jdbc.update("UPDATE promotion_rule SET first_rate_bps=?,repeat_rate_bps=?,region_reward=?,dividend_rate_bps=?,price=?,discount_bps=? WHERE identity=?",
                first,repeat,region,dividend,price,discount,identity);
        jdbc.update("UPDATE promotion_rule_state SET rule_version=?,platform_min_bps=? WHERE id=1",version,min);
        jdbc.update("INSERT INTO promotion_rule_version(rule_version,platform_min_bps) VALUES(?,?)",version,min);
        jdbc.update("INSERT INTO promotion_rule_version_item(identity,name,first_rate_bps,repeat_rate_bps,region_reward,"
                +"dividend_rate_bps,price,discount_bps,rule_version) SELECT identity,name,first_rate_bps,repeat_rate_bps,region_reward,"
                +"dividend_rate_bps,price,discount_bps,? FROM promotion_rule",version);
        RuleState next=new RuleState(version,min);
        jdbc.update("INSERT INTO promotion_rule_history(rule_version,identity,old_value,new_value,operator) VALUES(?,?,?,?,?)",
                version,identity,ruleMap(old,state).toString(),ruleMap(updated,next).toString(),operator);
        return ruleMap(updated,next);
    }

    static long longValue(Map<String,Object> values,String field,long fallback,long min,long max) {
        Object input=values.get(field);
        if(input==null) return fallback;
        try{
            long value=Long.parseLong(input.toString());
            if(value<min || value>max) throw new NumberFormatException();
            return value;
        }catch(NumberFormatException e){throw bad(field+" 参数无效");}
    }

    private static int intValue(Map<String,Object> values,String field,int fallback,int min,int max) {
        return Math.toIntExact(longValue(values,field,fallback,min,max));
    }

    private String searchUsers(String text,String alias,List<Object> args) {
        if(text==null||text.isBlank())return "";
        String q=text.trim(),like="%"+q+"%";
        args.addAll(List.of(like,like,q));
        // Aliases are fixed constants from the caller, never request data.
        return " AND ("+alias+".nick_name LIKE ? OR "+alias+".phone LIKE ? OR CAST("+alias+".id AS CHAR)=?)";
    }

    PageResult<Map<String,Object>> page(String select,String order,long current,long size,List<Object> args) {
        long p=Math.max(1,current),s=Math.min(Math.max(1,size),100);
        Long count=jdbc.queryForObject("SELECT COUNT(*) FROM ("+select+") t",Long.class,args.toArray());
        long total=count==null?0:count;
        if(p>1 && (p-1)>(total/s)) return PageResult.of(List.of(),p,s,total);
        List<Object> parameters=new ArrayList<>(args);
        parameters.add((p-1)*s);parameters.add(s);
        return PageResult.of(jdbc.queryForList(select+" ORDER BY "+order+" LIMIT ?,?",parameters.toArray()),p,s,total);
    }

    static void requireReason(String reason) {
        if(reason==null || reason.isBlank() || reason.length()>255) throw bad("请填写不超过255字的变更原因");
    }

    static BusinessException bad(String message) {return new BusinessException(ResultCode.BAD_REQUEST,message);}

    static <T> T first(List<T> rows) { return rows.isEmpty()?null:rows.get(0); }

    static Map<String,Object> map(Object... pairs) {
        Map<String,Object> result=new LinkedHashMap<>();
        for(int i=0;i<pairs.length;i+=2)result.put((String)pairs[i],pairs[i+1]);
        return result;
    }
}
