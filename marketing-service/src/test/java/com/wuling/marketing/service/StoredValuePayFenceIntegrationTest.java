package com.wuling.marketing.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.wuling.common.exception.BusinessException;
import com.wuling.marketing.mapper.StoredValueTxnMapper;
import com.wuling.user.mapper.AppUserMapper;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 验证营销真正的数据库幂等行、账户锁和补偿栅栏，不依赖远程流程模拟成功。 */
class StoredValuePayFenceIntegrationTest {
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private StoredValueService service;

    @BeforeEach void setup() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:pay-fence-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        jdbc=new JdbcTemplate(ds);
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        jdbc.execute("create table app_user(id bigint primary key,balance bigint,deleted int default 0,update_time datetime default current_timestamp)");
        jdbc.execute("create table stored_value_txn(id bigint auto_increment primary key,biz_no varchar(128) unique,user_id bigint,order_no varchar(64),operation_type varchar(16),amount bigint,status varchar(16),request_hash varchar(128),result_message varchar(500),create_time datetime default current_timestamp,update_time datetime default current_timestamp)");
        jdbc.execute("create table balance_pay_intent(id bigint auto_increment primary key,order_no varchar(64),status varchar(16),deleted int default 0)");
        try(var c=ds.getConnection()){
            Path root=Path.of("..","server","src","main","resources","db","migration");
            ScriptUtils.executeSqlScript(c,new FileSystemResource(root.resolve("V127__stored_value_funding.sql")));
            ScriptUtils.executeSqlScript(c,new FileSystemResource(root.resolve("V138__balance_pay_attempt_fence.sql")));
        }
        jdbc.update("insert into app_user(id,balance) values(1,100)");
        MybatisConfiguration configuration=new MybatisConfiguration();
        configuration.setEnvironment(new Environment("pay-fence",new SpringManagedTransactionFactory(),ds));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(StoredValueTxnMapper.class);
        configuration.addMapper(AppUserMapper.class);
        var session=new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
        service=new StoredValueService(null,null,null,null,session.getMapper(AppUserMapper.class),session.getMapper(StoredValueTxnMapper.class));
        ReflectionTestUtils.setField(service,"fundingService",new StoredValueFundingService(jdbc));
    }

    @Test void lateDebitCannotArriveAfterNoDebitCompensationButNextAttemptCanPay() throws Exception {
        CountDownLatch fenced=new CountDownLatch(1), finish=new CountDownLatch(1);
        var executor=Executors.newFixedThreadPool(2);
        try{
            var compensation=executor.submit(()->tx.execute(s->{
                String outcome=service.compensatePayAttempt(1L,60L,"PAY:ORDER1",1L);
                fenced.countDown();
                try{if(!finish.await(5,TimeUnit.SECONDS))throw new IllegalStateException("fence commit timeout");}
                catch(InterruptedException ex){throw new IllegalStateException(ex);}
                return outcome;
            }));
            assertTrue(fenced.await(5,TimeUnit.SECONDS));
            var late=executor.submit(()->assertThrows(BusinessException.class,()->tx.executeWithoutResult(s->service.payWithBalance(1L,60L,"PAY:ORDER1",1L))));
            finish.countDown();
            assertEquals("NO_DEBIT",compensation.get(5,TimeUnit.SECONDS));
            late.get(5,TimeUnit.SECONDS);
        }finally{executor.shutdownNow();}
        assertEquals(100L,balance());
        tx.executeWithoutResult(s->service.payWithBalance(1L,60L,"PAY:ORDER1",2L));
        tx.executeWithoutResult(s->service.payWithBalance(1L,60L,"PAY:ORDER1",2L));
        assertEquals(40L,balance());
        assertEquals(60L,jdbc.queryForObject("select sum(amount) from stored_value_funding_use",Long.class));
        assertEquals(Boolean.TRUE,tx.execute(s->service.confirmPayAttempt(1L,60L,"PAY:ORDER1",2L)));
        assertThrows(BusinessException.class,()->tx.execute(s->service.compensatePayAttempt(1L,60L,"PAY:ORDER1",1L)));
        assertEquals(40L,balance());
    }

    @Test void compensationPersistedBeforeTradeCrashCannotBeReusedAsSuccessfulDebit(){
        tx.executeWithoutResult(s->service.payWithBalance(1L,60L,"PAY:ORDER2",1L));
        assertEquals(40L,balance());
        assertEquals("COMPENSATED",tx.execute(s->service.compensatePayAttempt(1L,60L,"PAY:ORDER2",1L)));
        assertEquals(100L,balance());
        // 本地意图更新失败或超时后仍用原号补偿，不得重复返还；旧 PAY SUCCESS 是审计凭证而非新入账许可。
        assertEquals("COMPENSATED",tx.execute(s->service.compensatePayAttempt(1L,60L,"PAY:ORDER2",1L)));
        assertThrows(BusinessException.class,()->tx.executeWithoutResult(s->service.payWithBalance(1L,60L,"PAY:ORDER2",1L)));
        assertThrows(BusinessException.class,()->tx.executeWithoutResult(s->service.payWithBalance(1L,60L,"PAY:ORDER2",2L)));
        assertEquals(Boolean.FALSE,tx.execute(s->service.confirmPayAttempt(1L,60L,"PAY:ORDER2",1L)));
        assertEquals("SUCCESS",jdbc.queryForObject("select status from stored_value_txn where biz_no='PAY:ORDER2'",String.class));
        assertEquals(1,jdbc.queryForObject("select pay_fenced from stored_value_txn where biz_no='PAY:ORDER2'",Integer.class));
        assertEquals(1,jdbc.queryForObject("select count(*) from stored_value_txn where biz_no='COMP:ORDER2' and status='SUCCESS'",Integer.class));
        assertEquals(60L,jdbc.queryForObject("select sum(amount) from stored_value_funding_return",Long.class));
        assertEquals(100L,balance());
    }

    private long balance(){return jdbc.queryForObject("select balance from app_user where id=1",Long.class);}
}
