package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.annotation.Commit;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.annotation.Rollback;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringJUnitConfig(SpringTransactionRuntimePrecisionTest.Settings.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
public class SpringTransactionRuntimePrecisionTest {
    @Configuration(proxyBeanMethods = false)
    public static class Settings {
        @Bean
        public SingleConnectionDataSource database() {
            return new SingleConnectionDataSource("jdbc:h2:mem:", true);
        }

        @Bean
        public JdbcTemplate jdbc(DataSource database) {
            JdbcTemplate jdbc = new JdbcTemplate(database);
            jdbc.execute("create table marker (id int primary key)");
            return jdbc;
        }

        @Bean
        public PlatformTransactionManager transactions(DataSource database) {
            return new DataSourceTransactionManager(database);
        }

        @Bean
        public Partner partner() {
            return new Partner();
        }
    }

    public static class Partner {
        private final AtomicInteger calls = new AtomicInteger();

        public boolean active() {
            calls.incrementAndGet();
            return TransactionSynchronizationManager.isActualTransactionActive();
        }

        public int invocations() {
            return calls.get();
        }
    }

    public static class Merchant {
        public boolean authenticate() {
            throw new IllegalStateException("Должен вызываться тестовый двойник");
        }
    }

    @MockitoBean
    private Merchant merchant;

    @MockitoSpyBean
    private Partner partner;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager manager;

    @Test
    public void defaultRollbackIsControlledByTestContextEvenWithCheckedDeclaration() throws Exception {
        assertThat(TestTransaction.isActive()).isTrue();
        jdbc.update("insert into marker values (1)");
        assertThat(TestTransaction.isFlaggedForRollback()).isTrue();
        TestTransaction.end();
        assertThat(count(1)).isZero();
    }

    @Test
    @Commit
    public void explicitCommitPersistsTheRow() throws Exception {
        jdbc.update("insert into marker values (2)");
        assertThat(TestTransaction.isFlaggedForRollback()).isFalse();
        TestTransaction.end();
        assertThat(count(2)).isOne();
    }

    @Test
    @Rollback(false)
    public void flagForRollbackOverridesTheAnnotation() throws Exception {
        jdbc.update("insert into marker values (3)");
        assertThat(TestTransaction.isFlaggedForRollback()).isFalse();
        TestTransaction.flagForRollback();
        TestTransaction.end();
        assertThat(count(3)).isZero();
    }

    @Test
    public void onlyTheSpyExecutesItsBodyAndTheTemplateStartsANewScope() {
        when(merchant.authenticate()).thenReturn(true);
        assertThat(merchant.authenticate()).isTrue();
        verify(merchant).authenticate();
        int before = partner.invocations();
        assertThat(partner.active()).isTrue();
        verify(partner).active();
        assertThat(partner.invocations()).isEqualTo(before + 1);
        TestTransaction.end();
        assertThat(partner.active()).isFalse();
        Boolean inside = new TransactionTemplate(manager).execute(status -> partner.active());
        assertThat(inside).isTrue();
        assertThat(partner.active()).isFalse();
        assertThat(partner.invocations()).isEqualTo(before + 4);
    }

    private int count(int id) {
        return jdbc.queryForObject("select count(*) from marker where id = ?", Integer.class, id);
    }
}
