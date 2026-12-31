package com.wuling.promotion;

import com.wuling.common.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PromotionFlowTest {
    private JdbcTemplate jdbc;
    private PromotionIdentityService identities;
    private PromotionPurchaseService purchases;
    private TransactionTemplate tx;

    @BeforeEach
    void prepare() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:promotion-"+UUID.randomUUID()
                +";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        jdbc=new JdbcTemplate(ds);
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        jdbc.execute("CREATE TABLE app_user(id BIGINT PRIMARY KEY,nick_name VARCHAR(64),avatar VARCHAR(255),phone VARCHAR(32),status INT DEFAULT 1,deleted INT DEFAULT 0,referrer_id BIGINT,create_time DATETIME DEFAULT CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE biz_subject(id BIGINT AUTO_INCREMENT PRIMARY KEY,code VARCHAR(64) UNIQUE,name VARCHAR(128),subject_type VARCHAR(32),status VARCHAR(16),bound_user_id BIGINT,deleted INT DEFAULT 0)");
        jdbc.execute("CREATE TABLE user_role_grant(user_id BIGINT,subject_id BIGINT,role_code VARCHAR(32),status VARCHAR(16),deleted INT DEFAULT 0)");
        jdbc.execute("CREATE TABLE subject_account(subject_id BIGINT PRIMARY KEY,role_type VARCHAR(32))");
        jdbc.execute("CREATE TABLE sys_menu(code VARCHAR(64),name VARCHAR(64),deleted INT DEFAULT 0)");
        LegacyFanInheritanceTest.createLegacyTables(jdbc);
        jdbc.execute("CREATE TABLE promotion_fan_migration_review(fan_user_id BIGINT,candidate_parent_user_id BIGINT,"
                + "source VARCHAR(16),reason VARCHAR(32),historical_bound_at DATETIME,selected_parent_user_id BIGINT,"
                + "recorded_at DATETIME DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(fan_user_id,source,candidate_parent_user_id,reason))");
        // H2 cannot combine multiple ADD clauses in one ALTER. Adapt only that MySQL syntax.
        String migration=new String(new ClassPathResource("db/migration/V123__mall_promotion_identity.sql")
                .getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        migration=migration.replace("ADD COLUMN invite_code VARCHAR(24) NULL,","ADD COLUMN invite_code VARCHAR(24) NULL; ALTER TABLE app_user")
                .replace("DEFAULT 'TOURIST',","DEFAULT 'TOURIST'; ALTER TABLE app_user");
        var resource=new org.springframework.core.io.ByteArrayResource(migration.getBytes(StandardCharsets.UTF_8));
        try(Connection connection=ds.getConnection()) {
            ScriptUtils.executeSqlScript(connection,resource);
        }
        jdbc.update("INSERT INTO app_user(id,nick_name) VALUES(1,'A'),(2,'B'),(3,'C')");
        identities=new PromotionIdentityService(jdbc);
        purchases=new PromotionPurchaseService(jdbc,identities);
    }

    @Test
    void firstBindWinsAndAdminRebindMustNotIntroduceCycle() {
        String a=(String)tx.execute(status->identities.profile(1)).get("inviteCode");
        String b=(String)tx.execute(status->identities.profile(2)).get("inviteCode");
        tx.executeWithoutResult(status->identities.bind(3,a));
        tx.executeWithoutResult(status->identities.bind(3,b));
        assertThat(identities.parent(3)).isEqualTo(1L);
        tx.executeWithoutResult(status->identities.rebind(3,2,"测试改绑","admin:7"));
        assertThat(identities.parent(3)).isEqualTo(2L);
        assertThatThrownBy(()->tx.executeWithoutResult(status->identities.rebind(2,3,"循环","admin:7")))
                .isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_fan_relation_log WHERE fan_user_id=3",Long.class))
                .isEqualTo(2L);
    }

    @Test
    void firstScanDoesNotStealARegistrationReferralCreatedAfterMigration() {
        jdbc.update("UPDATE app_user SET referrer_id=1 WHERE id=3");
        String otherCode=(String)tx.execute(status->identities.profile(2)).get("inviteCode");

        tx.executeWithoutResult(status->identities.bind(3,otherCode));

        assertThat(identities.parent(3)).isEqualTo(1L);
        assertThat(jdbc.queryForList("SELECT binding_source FROM user_fan_relation_log WHERE fan_user_id=3",String.class))
                .containsExactly("LEGACY_REFERRER");
    }

    @Test
    void checkoutInheritsRecentReferralButOnlyFutureSnapshotsUseNewTierOrCorrection() {
        jdbc.update("UPDATE app_user SET referrer_id=1 WHERE id=3");

        var original=tx.execute(status->identities.resolve(3L));
        assertThat(original.ownerUserId()).isEqualTo(1L);
        assertThat(original.firstRateBps()).isZero();
        assertThat(original.repeatRateBps()).isZero();

        tx.executeWithoutResult(status->purchases.adminLevel(1,"VIP","晋级","admin:7"));
        var upgraded=tx.execute(status->identities.resolve(3L));
        assertThat(upgraded.ownerUserId()).isEqualTo(1L);
        assertThat(upgraded.firstRateBps()).isEqualTo(1000);
        assertThat(upgraded.repeatRateBps()).isEqualTo(200);
        assertThat(original.firstRateBps()).isZero();

        tx.executeWithoutResult(status->identities.rebind(3,2,"纠错","admin:7"));
        var corrected=tx.execute(status->identities.resolve(3L));
        assertThat(corrected.ownerUserId()).isEqualTo(2L);
        assertThat(upgraded.ownerUserId()).isEqualTo(1L);
        assertThat(upgraded.firstRateBps()).isEqualTo(1000);
    }

    @Test
    void cyclicHistoricalAttributionNeedsCorrectionRatherThanAssigningAnotherInviter() {
        jdbc.update("UPDATE app_user SET referrer_id=2 WHERE id=1");
        jdbc.update("UPDATE app_user SET referrer_id=1 WHERE id=2");
        String otherCode=(String)tx.execute(status->identities.profile(3)).get("inviteCode");
        assertThat(tx.execute(status->identities.resolve(1L)).ownerUserId()).isNull();

        assertThatThrownBy(()->tx.executeWithoutResult(status->identities.bind(1,otherCode)))
                .isInstanceOf(BusinessException.class);
        assertThat(identities.parent(1)).isNull();
        assertThat(jdbc.queryForList("SELECT reason FROM promotion_fan_migration_review WHERE fan_user_id=1", String.class))
                .contains("CYCLE");

        tx.executeWithoutResult(status->identities.rebind(1,3,"纠正历史环","admin:7"));
        assertThat(tx.execute(status->identities.resolve(2L)).ownerUserId()).isEqualTo(1L);
    }

    @Test
    void newScanCannotPreemptAnUnmaterializedLegacyChainThatWouldCreateCycle() {
        String code=(String)tx.execute(status->identities.profile(2)).get("inviteCode");
        // An old-channel registration or referral recorded after the inviter's code was generated.
        jdbc.update("UPDATE app_user SET referrer_id=1 WHERE id=2");

        assertThatThrownBy(()->tx.executeWithoutResult(status->identities.bind(1,code)))
                .isInstanceOf(BusinessException.class);
        assertThat(tx.execute(status->identities.resolve(2L)).ownerUserId()).isEqualTo(1L);
        assertThat(identities.parent(1)).isNull();
    }

    @Test
    void adminCorrectionCannotPreemptAnUnmaterializedLegacyChain() {
        jdbc.update("UPDATE app_user SET referrer_id=1 WHERE id=2");

        assertThatThrownBy(()->tx.executeWithoutResult(status->identities.rebind(1,2,"测试纠错","admin:7")))
                .isInstanceOf(BusinessException.class);
        assertThat(identities.parent(1)).isNull();
        assertThat(tx.execute(status->identities.resolve(2L)).ownerUserId()).isEqualTo(1L);
    }

    @Test
    void adminCorrectionMaterializesUnrecordedHistoricalOwnerForAudit() {
        jdbc.update("UPDATE app_user SET referrer_id=1 WHERE id=3");

        tx.executeWithoutResult(status->identities.rebind(3,2,"核实改绑","admin:7"));

        assertThat(identities.parent(3)).isEqualTo(2L);
        assertThat(jdbc.queryForList("SELECT binding_source FROM user_fan_relation_log WHERE fan_user_id=3 ORDER BY id",String.class))
                .containsExactly("LEGACY_REFERRER","ADMIN");
        assertThat(jdbc.queryForObject("SELECT old_parent_user_id FROM user_fan_relation_log WHERE fan_user_id=3 AND binding_source='ADMIN'",Long.class))
                .isEqualTo(1L);
    }

    @Test
    void firstRejectedBindingPreservesNewHistoricalCycleReview() {
        jdbc.update("UPDATE app_user SET referrer_id=2 WHERE id=1");
        jdbc.update("UPDATE app_user SET referrer_id=1 WHERE id=2");
        String otherCode=(String)tx.execute(status->identities.profile(3)).get("inviteCode");
        var factory=new ProxyFactory(identities);
        factory.addAdvice(new TransactionInterceptor(tx.getTransactionManager(),new AnnotationTransactionAttributeSource()));
        var service=(PromotionIdentityService)factory.getProxy();

        assertThatThrownBy(()->service.bind(1,otherCode)).isInstanceOf(BusinessException.class);

        assertThat(identities.parent(1)).isNull();
        assertThat(jdbc.queryForList("SELECT reason FROM promotion_fan_migration_review WHERE fan_user_id=1",String.class))
                .contains("CYCLE");
    }

    @Test
    void profileCountsUseTheSameNonDeletedFanPopulationAsTheList() {
        String code=(String)tx.execute(status->identities.profile(1)).get("inviteCode");
        tx.executeWithoutResult(status->identities.bind(2,code));
        tx.executeWithoutResult(status->identities.bind(3,code));
        jdbc.update("UPDATE user_fan_relation SET bound_at=?",LocalDate.now(PromotionIdentityService.SHANGHAI).atTime(12,0));
        jdbc.update("UPDATE app_user SET deleted=1 WHERE id=3");

        var profile=tx.execute(status->identities.profile(1));
        assertThat(profile).containsEntry("fanCount",1L).containsEntry("todayCount",1L);
        assertThat(identities.fans(1,1,20).getTotal()).isEqualTo(1L);
    }

    @Test
    void resolvesOverlappingIdentityAndCreatesOnePersonalAccount() {
        tx.executeWithoutResult(status->purchases.adminLevel(1,"AMBASSADOR","测试","admin:7"));
        tx.executeWithoutResult(status->identities.setPartnerTiers(1,List.of("PARTNER_COUNTY")));
        String code=(String)tx.execute(status->identities.profile(1)).get("inviteCode");
        tx.executeWithoutResult(status->identities.bind(2,code));
        var snapshot=tx.execute(status->identities.resolve(2L));
        assertThat(snapshot.ownerUserId()).isEqualTo(1L);
        assertThat(snapshot.firstRateBps()).isEqualTo(2000);
        assertThat(snapshot.repeatRateBps()).isEqualTo(300);
        assertThat(snapshot.regionReward()).isEqualTo(50);
        assertThat(snapshot.dividendTier()).isEqualTo("AMBASSADOR");
        assertThat(tx.execute(status->identities.resolve(2L)).ownerSubjectId()).isEqualTo(snapshot.ownerSubjectId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM subject_account",Long.class)).isEqualTo(1L);
    }

    @Test
    void upgradeUsesPriceDifferenceAndOnlyVerifiedPaymentChangesLevel() {
        var created=tx.execute(status->purchases.upgrade(1,"VIP","WECHAT","r1"));
        String no=(String)created.get("orderNo");
        assertThat(created.get("amount")).isEqualTo(19800L);
        assertThat(identities.activeUser(1).get("promoter_level")).isEqualTo("TOURIST");
        assertThatThrownBy(()->tx.executeWithoutResult(status->purchases.markPaid(no,"t1",1,"WECHAT")))
                .isInstanceOf(BusinessException.class);
        tx.executeWithoutResult(status->purchases.markPaid(no,"t1",19800,"WECHAT"));
        tx.executeWithoutResult(status->purchases.markPaid(no,"t1",19800,"WECHAT"));
        assertThat(identities.activeUser(1).get("promoter_level")).isEqualTo("VIP");
        var next=tx.execute(status->purchases.upgrade(1,"AMBASSADOR","WECHAT","r2"));
        assertThat(next.get("amount")).isEqualTo(178200L);
        String upgradeNo=(String)next.get("orderNo");
        tx.executeWithoutResult(status->purchases.markPaid(upgradeNo,"t2",178200,"WECHAT"));
        tx.executeWithoutResult(status->purchases.markRefunding(upgradeNo,"failed1",178200));
        assertThat(purchases.order(upgradeNo,1L)).containsEntry("refundable",false).containsEntry("payStatus","REFUNDING");
        assertThatThrownBy(()->tx.executeWithoutResult(status->purchases.upgrade(1,"PRINCIPAL","WECHAT","r3")))
                .isInstanceOf(BusinessException.class);
        tx.executeWithoutResult(status->purchases.markRefundFailed(upgradeNo,"failed1"));
        assertThat(purchases.order(upgradeNo,1L)).containsEntry("refundable",true).containsEntry("payStatus","PAID");
        tx.executeWithoutResult(status->purchases.markRefunding(upgradeNo,"refund1",178200));
        tx.executeWithoutResult(status->purchases.markRefunded(upgradeNo,"refund1",178200));
        tx.executeWithoutResult(status->purchases.markRefunded(upgradeNo,"refund1",178200));
        assertThat(identities.activeUser(1).get("promoter_level")).isEqualTo("VIP");
        assertThat(purchases.order(no,1L).get("refundable")).isEqualTo(true);
        assertThat(purchases.orders(1,1,20).getTotal()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM promotion_level_log WHERE user_id=1",Long.class)).isEqualTo(3L);
    }

    @Test
    void verifiedYeepayPaymentRecordsActualChannelInsteadOfRequestedWechat() {
        var created=tx.execute(status->purchases.upgrade(1,"VIP","WXPAY","yeepay-1"));
        String no=(String)created.get("orderNo");
        assertThat(created).containsEntry("payChannel","WXPAY");

        var paid=tx.execute(status->purchases.markPaid(no,"yeepay-transaction",19800,"YEEPAY"));

        assertThat(paid).containsEntry("payStatus","PAID").containsEntry("payChannel","YEEPAY");
        assertThat(purchases.order(no,1L)).containsEntry("payChannel","YEEPAY");
        assertThat(purchases.adminOrders(1,10,no).getRecords().get(0)).containsEntry("payChannel","YEEPAY");
    }

    @Test
    void repeatedVerifiedPaymentRepairsHistoricalChannelWithoutRepeatingLevelChange() {
        var created=tx.execute(status->purchases.upgrade(1,"VIP","WXPAY","yeepay-2"));
        String no=(String)created.get("orderNo");
        var paid=tx.execute(status->purchases.markPaid(no,"yeepay-transaction",19800,"YEEPAY"));
        jdbc.update("UPDATE promotion_purchase SET pay_channel='WXPAY' WHERE order_no=?",no);

        var verified=tx.execute(status->purchases.markPaid(no,"yeepay-transaction",19800,"YEEPAY"));

        assertThat(verified).containsEntry("payChannel","YEEPAY").containsEntry("paidAt",paid.get("paidAt"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM promotion_level_log WHERE user_id=1",Long.class)).isEqualTo(1L);
    }

    @Test
    void firstBindingRemainsUniqueAcrossConcurrentRequests() throws Exception {
        String a=(String)tx.execute(status->identities.profile(1)).get("inviteCode");
        String b=(String)tx.execute(status->identities.profile(2)).get("inviteCode");
        var executor=Executors.newFixedThreadPool(2);
        var start=new CountDownLatch(1);
        try {
            var taskA=executor.submit(()->{
                start.await();
                return tx.execute(status->identities.bind(3,a));
            });
            var taskB=executor.submit(()->{
                start.await();
                return tx.execute(status->identities.bind(3,b));
            });
            start.countDown();
            Object parent=taskA.get(5,TimeUnit.SECONDS).get("parentUserId");
            assertThat(taskB.get(5,TimeUnit.SECONDS).get("parentUserId")).isEqualTo(parent);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_fan_relation_log WHERE fan_user_id=3",
                    Long.class)).isEqualTo(1L);
        }finally{executor.shutdownNow();}
    }

    @Test
    void dailySnapshotUsesPriorLevelAndRuleWhenChangesHappenAfterMidnight() {
        var day=LocalDate.now(PromotionIdentityService.SHANGHAI).minusDays(1);
        tx.executeWithoutResult(status->purchases.adminLevel(1,"AMBASSADOR","旧等级","admin:7"));
        jdbc.update("UPDATE promotion_level_log SET create_time=? WHERE user_id=1",day.atStartOfDay());
        tx.executeWithoutResult(status->purchases.adminLevel(1,"PRINCIPAL","新等级","admin:7"));
        tx.executeWithoutResult(status->identities.updateRule("AMBASSADOR",Map.of("dividendRateBps",400),"admin:7"));
        var prior=tx.execute(status->identities.dividendTierAt(1,day));
        assertThat(prior.get("dividendTier")).isEqualTo("AMBASSADOR");
        assertThat(prior.get("dividendRateBps")).isEqualTo(300);
        assertThat(prior.get("ruleVersion")).isEqualTo(1L);
        var current=tx.execute(status->identities.dividendTier(1));
        assertThat(current.get("dividendTier")).isEqualTo("PRINCIPAL");
        assertThat(current.get("ruleVersion")).isEqualTo(2L);
    }

    @Test
    void cancelledPurchaseCanBeReplacedAndLateVerifiedMoneyRemainsRefundable() {
        var previous=tx.execute(status->purchases.upgrade(1,"VIP","WECHAT","cancel-1"));
        String no=(String)previous.get("orderNo");
        tx.executeWithoutResult(status->purchases.cancel(no));
        tx.executeWithoutResult(status->purchases.cancel(no));
        var replacement=tx.execute(status->purchases.upgrade(1,"AMBASSADOR","WECHAT","cancel-2"));
        assertThat(replacement.get("amount")).isEqualTo(198000L);
        tx.executeWithoutResult(status->purchases.markPaid(no,"late-payment",19800L,"WECHAT"));
        assertThat(identities.activeUser(1).get("promoter_level")).isEqualTo("TOURIST");
        assertThat(purchases.order(no,1L)).containsEntry("payStatus","PAID").containsEntry("refundable",true);
    }
}
