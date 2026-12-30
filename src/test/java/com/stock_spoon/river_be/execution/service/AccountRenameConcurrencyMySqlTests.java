package com.stock_spoon.river_be.execution.service;

import com.stock_spoon.river_be.account.dto.AccountNameUpdateRequest;
import com.stock_spoon.river_be.account.entity.Account;
import com.stock_spoon.river_be.account.repository.AccountRepository;
import com.stock_spoon.river_be.account.service.AccountService;
import com.stock_spoon.river_be.execution.repository.ExecutionRepository;
import com.stock_spoon.river_be.holding.repository.HoldingRepository;
import com.stock_spoon.river_be.market.OrderBook;
import com.stock_spoon.river_be.market.QuoteLevel;
import com.stock_spoon.river_be.order.dto.OrderCreateRequest;
import com.stock_spoon.river_be.order.entity.Order;
import com.stock_spoon.river_be.order.repository.OrderRepository;
import com.stock_spoon.river_be.user.entity.User;
import com.stock_spoon.river_be.user.repository.UserRepository;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;

/** Real MySQL/transactions; only quote time and an existing-name lookup are controlled. */
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.stock_spoon.river_be.execution.service.AccountRenameConcurrencyMySqlTests$SqlCapture"})
@EnabledIfEnvironmentVariable(named = "STOCKSPOON_MYSQL_URL", matches = "jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/stockspoon_lab(?:\\?.*)?")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(45)
public class AccountRenameConcurrencyMySqlTests {
    static final Instant NOW = Instant.parse("2026-10-01T01:00:00Z");

    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("STOCKSPOON_MYSQL_URL"));
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.datasource.username", () -> "root");
        registry.add("spring.datasource.password", () -> System.getenv("STOCKSPOON_MYSQL_PASSWORD"));
    }

    public static class SqlCapture implements StatementInspector {
        static final Queue<String> SQL = new ConcurrentLinkedQueue<>();
        @Override public String inspect(String sql) { SQL.add(sql); return sql; }
    }

    @TestConfiguration
    static class FixedTime {
        @Bean @Primary OrderExecutionService fixedExecution(AccountRepository accounts,
                OrderRepository orders, HoldingRepository holdings, ExecutionRepository executions) {
            return new OrderExecutionService(accounts, orders, holdings, executions, Clock.fixed(NOW, ZoneOffset.UTC));
        }
    }

    @MockitoSpyBean AccountRepository accounts;
    @Autowired UserRepository users;
    @Autowired AccountService names;
    @Autowired OrderExecutionService execution;
    @Autowired OrderRepository orders;
    @Autowired ExecutionRepository executions;
    @Autowired HoldingRepository holdings;
    @Autowired PlatformTransactionManager transactions;
    @Autowired DataSource datasource;

    private Account account() {
        return new TransactionTemplate(transactions).execute(ignored -> {
            var user = new User("격리 경합 검증");
            user.completeOnboarding();
            return accounts.saveAndFlush(new Account(users.save(user), "원래 계좌", 1_000_000, false));
        });
    }

    private void assertRealMySql() throws Exception {
        try (var connection = datasource.getConnection()) {
            assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("MySQL");
            assertThat(connection.getMetaData().getURL()).contains("127.0.0.1");
        }
    }

    private boolean accountLockWait() {
        return new JdbcTemplate(datasource).queryForObject("""
                select count(*) from performance_schema.data_lock_waits w
                join performance_schema.data_locks l
                  on l.engine_lock_id = w.requesting_engine_lock_id and l.engine = w.engine
                where l.object_schema = database() and l.object_name = 'accounts'
                """, Long.class) > 0;
    }

    @RepeatedTest(3)
    void renamingCannotUndoACommittedMarketBuy() throws Exception {
        assertRealMySql();
        Account account = account();
        long id = account.getId(), user = account.getUser().getId();
        var renameRead = new CountDownLatch(1);
        var releaseRename = new CountDownLatch(1);
        // The chosen name is absent. This spy only pauses after account loading; DB updates are real.
        doAnswer(call -> {
            renameRead.countDown();
            if (!releaseRename.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("rename gate timeout");
            return false;
        }).when(accounts).existsByUserIdAndNameIgnoreCaseAndIdNot(user, "변경 계좌", id);
        SqlCapture.SQL.clear();
        boolean waited = false;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var rename = pool.submit(() -> names.rename(user, id, new AccountNameUpdateRequest("변경 계좌")));
            try {
                assertThat(renameRead.await(5, TimeUnit.SECONDS)).isTrue();
                var buy = pool.submit(() -> execution.executeMarket(user, id,
                        new OrderCreateRequest("005930", "buy", "market", null, 1L, null, null, List.of(), null, null),
                        Order.Source.USER,
                        new OrderBook("005930", List.of(new QuoteLevel(BigDecimal.valueOf(100_000), 1)),
                                List.of(), LocalTime.of(10, 0), NOW), Map.of(), () -> {}));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (!buy.isDone() && !waited && System.nanoTime() < deadline) {
                    waited = accountLockWait();
                    if (!waited) Thread.sleep(20);
                }
                assertThat(buy.isDone() || waited).as("buy must commit or demonstrably wait for the account row").isTrue();
                releaseRename.countDown();
                rename.get(8, TimeUnit.SECONDS);
                buy.get(8, TimeUnit.SECONDS);
            } finally { releaseRename.countDown(); }
        }
        Account result = accounts.findById(id).orElseThrow();
        long quantity = holdings.findByAccountIdAndStockCode(id, "005930").orElseThrow().getQuantity();
        long fills = executions.findAll().stream().filter(e -> orders.findById(e.getOrderId()).orElseThrow().getAccountId() == id).count();
        var updates = SqlCapture.SQL.stream().filter(s -> s.toLowerCase(Locale.ROOT).startsWith("update accounts ")).toList();
        System.out.printf("STOCKSPOON_RENAME_LAB cash=%d quantity=%d fills=%d accountLockWait=%s updates=%s%n",
                result.getCashBalance(), quantity, fills, waited, updates);
        assertThat(result.getName()).isEqualTo("변경 계좌");
        assertThat(quantity).isEqualTo(1);
        assertThat(fills).isEqualTo(1);
        assertThat(result.getCashBalance()).as("name-only update must preserve the debit").isEqualTo(900_000);
    }

    @Test
    void simpleRenamePreservesAssetsAndRejectsAnotherUsersAccount() throws Exception {
        assertRealMySql();
        Account account = account();
        names.rename(account.getUser().getId(), account.getId(), new AccountNameUpdateRequest("정상 변경"));
        Account after = accounts.findById(account.getId()).orElseThrow();
        assertThat(after.getName()).isEqualTo("정상 변경");
        assertThat(after.getCashBalance()).isEqualTo(1_000_000);
        Account other = account();
        assertThatThrownBy(() -> names.rename(other.getUser().getId(), account.getId(),
                new AccountNameUpdateRequest("권한 없음")))
                .isInstanceOfSatisfying(com.stock_spoon.river_be.account.exception.AccountException.class,
                        error -> assertThat(error.code()).isEqualTo("ACCOUNT_NOT_FOUND"));
    }
}
