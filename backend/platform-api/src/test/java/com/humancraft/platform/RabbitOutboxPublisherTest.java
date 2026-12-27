package com.humancraft.platform;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class RabbitOutboxPublisherTest {
    private static final String PAYLOAD = """
        {"jobId":"f822c546-fcef-4607-a9ab-45df677a9c73",
         "correlationId":"a9f5569b-b7da-44ab-b72f-cae575ef6128"}
        """;

    @Test
    void confirmedMessageIsMarkedPublished() {
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate();
        RabbitOutboxPublisher publisher = publisher(jdbc, new ConfirmingRabbitTemplate(ConfirmMode.ACK), 100);

        publisher.publishAvailable();

        assertTrue(jdbc.updates.stream().anyMatch(sql -> sql.contains("published = TRUE")));
        assertFalse(jdbc.updates.stream().anyMatch(sql -> sql.contains("available_at = now()")));
    }

    @Test
    void rejectedConfirmationRemainsPendingForRetry() {
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate();
        RabbitOutboxPublisher publisher = publisher(jdbc, new ConfirmingRabbitTemplate(ConfirmMode.NACK), 100);

        publisher.publishAvailable();

        assertFalse(jdbc.updates.stream().anyMatch(sql -> sql.contains("published = TRUE")));
        assertTrue(jdbc.updates.stream().anyMatch(sql -> sql.contains("available_at = now()")));
    }

    @Test
    void lostConfirmationIsRetriedWithoutClaimingDeliveryWasPublished() {
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate();
        RabbitOutboxPublisher publisher = publisher(jdbc, new ConfirmingRabbitTemplate(ConfirmMode.LOST), 5);

        publisher.publishAvailable();

        assertFalse(jdbc.updates.stream().anyMatch(sql -> sql.contains("published = TRUE")));
        assertTrue(jdbc.updates.stream().anyMatch(sql -> sql.contains("available_at = now()")));
    }

    private RabbitOutboxPublisher publisher(
            RecordingJdbcTemplate jdbc, RabbitTemplate rabbit, long confirmTimeoutMilliseconds) {
        return new RabbitOutboxPublisher(
            jdbc,
            new DirectTransactionTemplate(),
            rabbit,
            new ObjectMapper(),
            "processing",
            "processing.retry",
            "processing.dead",
            1000,
            confirmTimeoutMilliseconds,
            1);
    }

    private enum ConfirmMode { ACK, NACK, LOST }

    private static final class ConfirmingRabbitTemplate extends RabbitTemplate {
        private final Channel channel = mock(Channel.class);
        private final ConfirmMode mode;

        private ConfirmingRabbitTemplate(ConfirmMode mode) {
            this.mode = mode;
        }

        @Override
        public <T> T execute(ChannelCallback<T> action) {
            try {
                return action.doInRabbit(channel);
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void convertAndSend(
                String exchange, String routingKey, Object message,
                org.springframework.amqp.core.MessagePostProcessor processor,
                CorrelationData correlationData) {
            if (mode == ConfirmMode.ACK) {
                correlationData.getFuture().complete(new CorrelationData.Confirm(true, ""));
            } else if (mode == ConfirmMode.NACK) {
                correlationData.getFuture().complete(new CorrelationData.Confirm(false, "broker rejected"));
            }
        }
    }

    private static final class RecordingJdbcTemplate extends JdbcTemplate {
        private final UUID id = UUID.randomUUID();
        private final List<String> updates = new ArrayList<>();

        @Override
        public List<Map<String, Object>> queryForList(String sql) {
            return List.of(Map.of("id", id, "payload", PAYLOAD, "publish_attempts", 0));
        }

        @Override
        public int update(String sql, Object... args) {
            updates.add(sql);
            return 1;
        }
    }

    private static final class DirectTransactionTemplate extends TransactionTemplate {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            TransactionStatus status = new SimpleTransactionStatus();
            return action.doInTransaction(status);
        }
    }
}
