package com.pm.transactionservice.events;

import com.pm.transactionservice.configuration.KafkaConfiguration;
import com.pm.transactionservice.entity.sql.CurrencyType;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.serializer.JacksonJsonSerializer;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * notification-service has its own copy of the event class, so the two services agree on a
 * short type name instead of a Java class name. The other half of this contract is tested in
 * notification-service.
 */
class TransferCompletedEventTypeTest {

    @Test
    void transferCompletedEvent_IsSentUnderTheSharedTypeName() {
        TransferCompletedEvent event = TransferCompletedEvent.builder()
                .transferId(UUID.randomUUID())
                .amount(new BigDecimal("100.00"))
                .currency(CurrencyType.KZT)
                .completedAt(Instant.now())
                .build();
        Headers headers = new RecordHeaders();

        KafkaConfiguration configuration = new KafkaConfiguration();
        ReflectionTestUtils.setField(configuration, "bootstrapServers", "localhost:9092");

        try (JacksonJsonSerializer<Object> serializer = new JacksonJsonSerializer<>()) {
            serializer.configure(configuration.producerFactory().getConfigurationProperties(), false);
            serializer.serialize("transfer.completed", headers, event);
        }

        assertThat(new String(headers.lastHeader("__TypeId__").value(), StandardCharsets.UTF_8))
                .isEqualTo("transferCompletedEvent");
    }
}
