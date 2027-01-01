package com.pm.notificationservice.events;

import com.pm.notificationservice.configuration.KafkaConfiguration;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.serializer.JacksonJsonDeserializer;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** The other half of the contract is tested in transaction-service. */
class TransferCompletedEventTypeTest {

    @Test
    void transferCompletedEvent_IsReadFromTheSharedTypeName() {
        // a message as transaction-service sends it
        Headers headers = new RecordHeaders();
        headers.add("__TypeId__", "transferCompletedEvent".getBytes(StandardCharsets.UTF_8));
        byte[] json = """
                {"transferId":"11111111-1111-1111-1111-111111111111",
                 "fromAccountId":"22222222-2222-2222-2222-222222222222",
                 "toAccountId":"33333333-3333-3333-3333-333333333333",
                 "amount":100.00,"currency":"KZT",
                 "initiatedBy":"44444444-4444-4444-4444-444444444444",
                 "completedAt":"2026-01-01T10:00:00Z","email":"user@example.com"}
                """.getBytes(StandardCharsets.UTF_8);

        KafkaConfiguration configuration = new KafkaConfiguration();
        ReflectionTestUtils.setField(configuration, "bootstrapServers", "localhost:9092");

        Object event;
        try (JacksonJsonDeserializer<Object> deserializer = new JacksonJsonDeserializer<>()) {
            deserializer.configure(configuration.consumerFactory().getConfigurationProperties(), false);
            event = deserializer.deserialize("transfer.completed", headers, json);
        }

        assertThat(event).isInstanceOfSatisfying(TransferCompletedEvent.class, e -> {
            assertThat(e.getAmount()).isEqualByComparingTo("100");
            assertThat(e.getCurrency()).isEqualTo("KZT");
            assertThat(e.getEmail()).isEqualTo("user@example.com");
        });
    }
}
