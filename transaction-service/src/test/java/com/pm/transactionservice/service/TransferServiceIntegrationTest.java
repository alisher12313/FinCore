package com.pm.transactionservice.service;

import com.pm.transactionservice.client.AccountTransferClient;
import com.pm.transactionservice.client.dto.AccountResponseDto;
import com.pm.transactionservice.client.dto.InternalTransferRequestDto;
import com.pm.transactionservice.dto.CreateTransferRequestDto;
import com.pm.transactionservice.entity.sql.CurrencyType;
import com.pm.transactionservice.entity.sql.Transaction;
import com.pm.transactionservice.entity.sql.TransactionStatus;
import com.pm.transactionservice.events.KafkaEventPublisher;
import com.pm.transactionservice.mapper.TransferMapper;
import com.pm.transactionservice.repository.nosql.AuditLogRepository;
import com.pm.transactionservice.repository.sql.TransferRepository;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs TransferService against a real PostgreSQL with a pool of 5 connections.
 *
 * A transfer calls account-service in the middle of its work. If it keeps a connection
 * during that call and then asks for a second one, a handful of parallel transfers take
 * the whole pool and wait for each other until they time out. Needs Docker running.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Import({TransferService.class, TransferServiceIntegrationTest.MongoConfig.class})
@TestPropertySource(properties = {
        "account.service.url=localhost/account",
        "app.kafka-topics.topic-transaction-complete=transfer.completed",
        "spring.datasource.hikari.maximum-pool-size=5",
        "spring.datasource.hikari.connection-timeout=3000"
})
// Every repository call must commit on its own, like in production.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TransferServiceIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @TestConfiguration
    static class MongoConfig {
        // @EnableMongoAuditing on the application class needs it, even though this test uses no MongoDB
        @Bean
        MongoMappingContext mongoMappingContext() {
            return new MongoMappingContext();
        }
    }

    @Autowired
    private TransferService transferService;
    @Autowired
    private TransferRepository transferRepository;
    @Autowired
    private DataSource dataSource;

    @MockitoBean
    private AccountTransferClient accountTransferClient;
    @MockitoBean
    private TransferMapper transferMapper;
    @MockitoBean
    private AuditLogRepository auditLogRepository;
    @MockitoBean
    private KafkaEventPublisher kafkaEventPublisher;
    @MockitoBean
    private RedisTemplate<String, Object> redisTemplate;

    /** Most connections in use at any moment while account-service was being called. */
    private final AtomicInteger connectionsHeldDuringRemoteCall = new AtomicInteger();

    @BeforeEach
    void setUp() {
        transferRepository.deleteAll();
        connectionsHeldDuringRemoteCall.set(0);

        @SuppressWarnings("unchecked")
        ValueOperations<String, Object> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), any(), any(Duration.class))).thenReturn(true);

        when(accountTransferClient.getAccountByUserId(any())).thenAnswer(call -> remoteCall(account("KZ1")));
        when(accountTransferClient.getAccountByAccountNumber("KZ2")).thenAnswer(call -> remoteCall(account("KZ2")));
        doAnswer(call -> remoteCall(null)).when(accountTransferClient).internalTransfer(any(InternalTransferRequestDto.class));
    }

    private ResponseEntity<AccountResponseDto> remoteCall(AccountResponseDto body) throws InterruptedException {
        int active = ((HikariDataSource) dataSource).getHikariPoolMXBean().getActiveConnections();
        connectionsHeldDuringRemoteCall.accumulateAndGet(active, Math::max);
        Thread.sleep(20); // network time, so that parallel transfers overlap
        return body == null ? null : ResponseEntity.ok(body);
    }

    private static AccountResponseDto account(String number) {
        AccountResponseDto dto = new AccountResponseDto();
        dto.setId(UUID.randomUUID());
        dto.setAccountNumber(number);
        dto.setCurrency(CurrencyType.KZT);
        return dto;
    }

    private static Jwt newUser() {
        return Jwt.withTokenValue("t").header("alg", "none")
                .subject(UUID.randomUUID().toString()).claim("email", "user@example.com").build();
    }

    private static CreateTransferRequestDto request(String key) {
        return new CreateTransferRequestDto("KZ2", new BigDecimal("10"), CurrencyType.KZT, key);
    }

    @Test
    void parallelTransfers_MoreThanPoolSize_AllComplete() throws Exception {
        int threads = 20;            // four times the connection pool
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Transaction>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String key = "key-" + i;
            futures.add(pool.submit(() -> {
                start.await();
                return transferService.createTransfer(request(key), newUser());
            }));
        }
        start.countDown();           // release all threads at once
        for (Future<Transaction> f : futures) {
            assertThat(f.get(30, TimeUnit.SECONDS).getStatus()).isEqualTo(TransactionStatus.DONE);
        }
        pool.shutdown();

        assertThat(transferRepository.findAll()).hasSize(threads)
                .allMatch(t -> t.getStatus() == TransactionStatus.DONE);
    }

    @Test
    void createTransfer_HoldsNoConnectionWhileCallingAccountService() {
        transferService.createTransfer(request("single"), newUser());

        assertThat(connectionsHeldDuringRemoteCall.get()).isZero();
    }

    @Test
    void getHistory_HoldsNoConnectionWhileCallingAccountService() {
        transferService.getHistory(null, null, null, PageRequest.of(0, 10), newUser());

        assertThat(connectionsHeldDuringRemoteCall.get()).isZero();
    }
}
