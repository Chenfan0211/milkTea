package com.wuling.promotion;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.util.*;

/** Inherits a historical owner without overwriting an existing marketplace fan relation. */
public class LegacyFanInheritance {
    private final JdbcTemplate jdbc;

    public LegacyFanInheritance(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record Candidate(long fanId, long parentId, String source, Timestamp boundAt,
                             boolean estimatedTime, String invalidReason) {}

    record Inheritance(Long parentId, boolean cycle) {}

    /** Caller must use one transaction. The same rule-state lock is used by ordinary and admin binding. */
    public void migrateAll() {
        jdbc.queryForObject("SELECT id FROM promotion_rule_state WHERE id=1 FOR UPDATE", Long.class);
        Map<Long, Long> parents = new HashMap<>();
        jdbc.query("SELECT fan_user_id,parent_user_id FROM user_fan_relation", rs -> {
            parents.put(rs.getLong(1), rs.getLong(2));
        });
        Map<Long, List<Candidate>> historical = new LinkedHashMap<>();
        for (Candidate candidate : candidates(null)) {
            historical.computeIfAbsent(candidate.fanId(), ignored -> new ArrayList<>()).add(candidate);
        }

        Map<Long, Long> proposed = new HashMap<>(parents);
        for (var entry : historical.entrySet()) {
            Candidate best = best(entry.getValue());
            if (best != null) proposed.putIfAbsent(best.fanId(), best.parentId());
        }
        Map<Long, Boolean> cycles = new HashMap<>();
        for (var entry : historical.entrySet()) {
            long fanId = entry.getKey();
            Candidate winner = best(entry.getValue());
            Long existing = parents.get(fanId);
            boolean cycle = existing == null && winner != null && hasCycle(fanId, proposed, cycles);
            inherit(entry.getValue(), existing, winner, cycle);
        }
    }

    /** Historical data can also be written later by the existing registration or reward flows. */
    boolean hasCandidates(long userId) {
        return !candidates(userId).isEmpty();
    }

    /** Caller already holds the rule-state and user locks. */
    Inheritance inheritIfNeeded(long userId) {
        Long existing = parentForUpdate(userId);
        if (existing != null) return new Inheritance(existing, false);
        List<Candidate> candidates = candidates(userId);
        Candidate winner = best(candidates);
        boolean cycle = winner != null && hasProspectiveCycle(userId, winner.parentId());
        return inherit(candidates, existing, winner, cycle);
    }

    private Inheritance inherit(List<Candidate> candidates, Long existing, Candidate winner, boolean cycle) {
        Long selected = existing;
        if (selected == null && winner != null && !cycle) {
            addRelation(winner);
            selected = winner.parentId();
        }
        for (Candidate candidate : candidates) {
            if (candidate.invalidReason() != null) {
                review(candidate, candidate.invalidReason(), selected);
            } else if (cycle && candidate == winner) {
                review(candidate, "CYCLE", null);
            } else if (cycle && winner != null && candidate.parentId() != winner.parentId()) {
                review(candidate, "LOWER_PRIORITY", null);
            } else if (selected != null && selected.longValue() != candidate.parentId()) {
                review(candidate, "LOWER_PRIORITY", selected);
            }
            if (candidate == winner && candidate.estimatedTime() && selected != null
                    && selected.longValue() == candidate.parentId()) {
                review(candidate, "ESTIMATED_TIME", selected);
            }
        }
        return new Inheritance(selected, cycle);
    }

    private void addRelation(Candidate candidate) {
        // Only insert. A repeated run or another binding must never replace a marketplace owner.
        jdbc.update("INSERT INTO user_fan_relation(fan_user_id,parent_user_id,binding_source,bound_at) VALUES(?,?,?,?)",
                candidate.fanId(), candidate.parentId(), candidate.source(), candidate.boundAt());
        jdbc.update("INSERT INTO user_fan_relation_log(fan_user_id,old_parent_user_id,parent_user_id,binding_source,operator,reason)"
                        + " VALUES(?,NULL,?,?,?,?)",
                candidate.fanId(), candidate.parentId(), candidate.source(), "system:legacy-migration", "继承历史有效邀请归属");
    }

    private void review(Candidate candidate, String reason, Long selected) {
        jdbc.update("INSERT INTO promotion_fan_migration_review(fan_user_id,candidate_parent_user_id,source,reason,"
                        + "historical_bound_at,selected_parent_user_id) VALUES(?,?,?,?,?,?)"
                        + " ON DUPLICATE KEY UPDATE reason=VALUES(reason)",
                candidate.fanId(), candidate.parentId(), candidate.source(), reason, candidate.boundAt(), selected);
    }

    boolean hasProspectiveCycle(long userId, long candidateId) {
        Set<Long> visited = new HashSet<>();
        visited.add(userId);
        Long cursor = candidateId;
        while (cursor != null) {
            if (!visited.add(cursor)) return true;
            Long existing = parentForUpdate(cursor);
            if (existing != null) {
                cursor = existing;
            } else {
                Candidate reachable = best(candidates(cursor));
                cursor = reachable == null ? null : Long.valueOf(reachable.parentId());
            }
        }
        return false;
    }

    private static boolean hasCycle(long start, Map<Long, Long> parents, Map<Long, Boolean> memo) {
        Set<Long> path = new HashSet<>();
        Long cursor = start;
        boolean cycle = false;
        while (cursor != null) {
            if (memo.containsKey(cursor)) {
                cycle = memo.get(cursor);
                break;
            }
            if (!path.add(cursor)) {
                cycle = true;
                break;
            }
            cursor = parents.get(cursor);
        }
        for (Long userId : path) memo.put(userId, cycle);
        return cycle;
    }

    private Long parentForUpdate(long userId) {
        List<Long> rows = jdbc.queryForList("SELECT parent_user_id FROM user_fan_relation WHERE fan_user_id=? FOR UPDATE",
                Long.class, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Candidate best(List<Candidate> candidates) {
        return candidates.stream().filter(candidate -> candidate.invalidReason() == null).findFirst().orElse(null);
    }

    private List<Candidate> candidates(Long userId) {
        // user_leader must still satisfy the old LeaderAttributionService's active role and subject rules.
        // app_user.referrer_id is the registration-time authority; referral_record is only a fallback.
        String sql = """
                SELECT c.*,fan.status AS fan_status,fan.deleted AS fan_deleted,
                       parent.status AS parent_status,parent.deleted AS parent_deleted
                  FROM (
                    SELECT l.user_id AS fan_id,l.leader_user_id AS parent_id,'LEGACY_LEADER' AS source,
                           1 AS priority,COALESCE(l.bound_at,l.create_time) AS bound_at,
                           CASE WHEN l.bound_at IS NULL THEN 1 ELSE 0 END AS estimated_time,
                           CASE WHEN EXISTS (
                                SELECT 1 FROM user_role_grant g JOIN biz_subject s ON s.id=g.subject_id
                                 WHERE g.user_id=l.leader_user_id AND g.subject_id=l.leader_subject_id
                                   AND UPPER(g.role_code)='LEADER' AND g.status='active' AND g.deleted=0
                                   AND s.subject_type='LEADER' AND s.status='active' AND s.deleted=0
                           ) THEN 1 ELSE 0 END AS source_active
                      FROM user_leader l WHERE l.deleted=0
                """ + (userId == null ? "" : " AND l.user_id=?") + """
                    UNION ALL
                    SELECT u.id,u.referrer_id,'LEGACY_REFERRER',2,u.create_time,0,1
                      FROM app_user u WHERE u.referrer_id IS NOT NULL
                """ + (userId == null ? "" : " AND u.id=?") + """
                    UNION ALL
                    SELECT r.invitee_user_id,r.inviter_user_id,'LEGACY_REFERRAL',3,r.create_time,1,1
                      FROM referral_record r WHERE r.deleted=0
                """ + (userId == null ? "" : " AND r.invitee_user_id=?") + """
                  ) c
                  LEFT JOIN app_user fan ON fan.id=c.fan_id
                  LEFT JOIN app_user parent ON parent.id=c.parent_id
                 ORDER BY c.fan_id,c.priority
                """;
        Object[] args = userId == null ? new Object[0] : new Object[]{userId, userId, userId};
        return jdbc.query(sql, (rs, rowNum) -> {
            long fanId = rs.getLong("fan_id");
            long parentId = rs.getLong("parent_id");
            String invalidReason = null;
            if (fanId == parentId) invalidReason = "SELF_BINDING";
            else if (rs.getInt("fan_status") != 1 || rs.getInt("fan_deleted") != 0
                    || rs.getInt("parent_status") != 1 || rs.getInt("parent_deleted") != 0) {
                invalidReason = "INVALID_USER";
            } else if (!rs.getBoolean("source_active")) invalidReason = "INACTIVE_LEADER";
            return new Candidate(fanId, parentId, rs.getString("source"), rs.getTimestamp("bound_at"),
                    rs.getBoolean("estimated_time"), invalidReason);
        }, args);
    }
}
