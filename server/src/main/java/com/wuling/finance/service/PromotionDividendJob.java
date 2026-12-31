package com.wuling.finance.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

@Component
public class PromotionDividendJob {
    private static final Logger log = LoggerFactory.getLogger(PromotionDividendJob.class);
    private final JdbcTemplate jdbc;
    private final PromotionDividendService service;

    public PromotionDividendJob(JdbcTemplate jdbc, PromotionDividendService service) {
        this.jdbc = jdbc;
        this.service = service;
    }

    @Scheduled(cron = "0 */10 * * * *", zone = "Asia/Shanghai")
    public void settle() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        for (LocalDate date : jdbc.query("select s.promotion_completed_date from split_snapshot s left join promotion_dividend_batch b on b.stat_date=s.promotion_completed_date "
                        + "where s.promotion_completed_date<? and s.deleted=0 and (b.id is null or b.next_settle_at<=current_timestamp) "
                        + "group by s.promotion_completed_date order by min(coalesce(b.next_settle_at,cast('1970-01-01 00:00:00' as datetime))),s.promotion_completed_date desc limit 100",
                (rs, i) -> rs.getDate(1).toLocalDate(), today)) {
            try {
                service.settleDay(date);
            } catch (Exception e) {
                // 本轮事务失败不覆盖另一实例刚确认的结算状态。按下一次计划重读目标。
                jdbc.update("update promotion_dividend_batch set next_settle_at=? where stat_date=?",LocalDateTime.now().plusMinutes(10),date);
                log.error("商城日分红结算待重试 date={}", date, e);
            }
        }
    }
}
