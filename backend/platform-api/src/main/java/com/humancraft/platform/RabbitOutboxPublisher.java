package com.humancraft.platform;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(name = "rabbitmq.enabled", havingValue = "true")
public class RabbitOutboxPublisher {
    private static final Logger LOGGER = LoggerFactory.getLogger(RabbitOutboxPublisher.class);
    private static final int MAX_BACKOFF_SECONDS = 60;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final RabbitTemplate rabbit;
    private final ObjectMapper objectMapper;
    private final String queue;
    private final String retryQueue;
    private final String deadLetterQueue;
    private final int retryDelayMilliseconds;
    private final long confirmTimeoutMilliseconds;
    private final int batchSize;

    public RabbitOutboxPublisher(
            JdbcTemplate jdbc,
            TransactionTemplate transactions,
            RabbitTemplate rabbit,
            ObjectMapper objectMapper,
            @Value("${rabbitmq.queue:humancraft.processing}") String queue,
            @Value("${rabbitmq.retry-queue:humancraft.processing.retry}") String retryQueue,
            @Value("${rabbitmq.dead-letter-queue:humancraft.processing.dead}") String deadLetterQueue,
            @Value("${rabbitmq.retry-delay-ms:2000}") int retryDelayMilliseconds,
            @Value("${rabbitmq.confirm-timeout-ms:10000}") long confirmTimeoutMilliseconds,
            @Value("${rabbitmq.publisher-batch-size:20}") int batchSize) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.rabbit = rabbit;
        this.objectMapper = objectMapper;
        this.queue = queue;
        this.retryQueue = retryQueue;
        this.deadLetterQueue = deadLetterQueue;
        this.retryDelayMilliseconds = retryDelayMilliseconds;
        this.confirmTimeoutMilliseconds = confirmTimeoutMilliseconds;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${rabbitmq.publisher-poll-ms:500}")
    public void publishAvailable() {
        for (int published = 0; published < batchSize; published++) {
            OutboxRecord record = claimOne();
            if (record == null) return;
            try {
                publish(record);
                markPublished(record);
            } catch (Exception e) {
                releaseForRetry(record, e);
                LOGGER.error("Outbox publish failed; entry {} remains pending for retry", record.id(), e);
            }
        }
    }

    private OutboxRecord claimOne() {
        return transactions.execute(status -> {
            var rows = jdbc.queryForList("""
                SELECT id, payload, publish_attempts
                FROM durable_queue_outbox
                WHERE published = FALSE
                  AND dead_lettered = FALSE
                  AND available_at <= now()
                  AND (claim_until IS NULL OR claim_until < now())
                ORDER BY created_at, id
                FOR UPDATE SKIP LOCKED
                LIMIT 1
                """);
            if (rows.isEmpty()) return null;
            Map<String, Object> row = rows.get(0);
            UUID id = UUID.fromString(row.get("id").toString());
            UUID claimId = UUID.randomUUID();
            int attempts = ((Number) row.get("publish_attempts")).intValue() + 1;
            int claimed = jdbc.update("""
                UPDATE durable_queue_outbox
                SET claim_id = ?, claim_until = now() + interval '60 seconds',
                    publish_attempts = ?
                WHERE id = ? AND published = FALSE
                """, claimId, attempts, id);
            if (claimed != 1) throw new IllegalStateException("Could not claim outbox row " + id);
            return new OutboxRecord(id, claimId, row.get("payload").toString(), attempts);
        });
    }

    private void publish(OutboxRecord record) throws Exception {
        JsonNode payload = objectMapper.readTree(record.payload());
        String jobId = requiredText(payload, "jobId");
        String correlationId = requiredText(payload, "correlationId");
        ensureTopology();

        CorrelationData confirmation = new CorrelationData(UUID.randomUUID().toString());
        rabbit.convertAndSend("", queue, record.payload(), message -> {
            var properties = message.getMessageProperties();
            properties.setContentType("application/json");
            properties.setContentEncoding(StandardCharsets.UTF_8.name());
            properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            properties.setMessageId(jobId);
            properties.setCorrelationId(correlationId);
            properties.setHeader("schemaVersion", 1);
            return message;
        }, confirmation);

        CorrelationData.Confirm result = confirmation.getFuture()
            .get(confirmTimeoutMilliseconds, TimeUnit.MILLISECONDS);
        if (!result.isAck()) {
            throw new IllegalStateException("RabbitMQ rejected publish: " + result.getReason());
        }
        if (confirmation.getReturned() != null) {
            throw new IllegalStateException("RabbitMQ returned an unroutable processing message");
        }
    }

    private void ensureTopology() {
        rabbit.execute((Channel channel) -> {
            channel.queueDeclare(deadLetterQueue, true, false, false, null);
            channel.queueDeclare(retryQueue, true, false, false, Map.of(
                "x-message-ttl", retryDelayMilliseconds,
                "x-dead-letter-exchange", "",
                "x-dead-letter-routing-key", queue));
            channel.queueDeclare(queue, true, false, false, Map.of(
                "x-dead-letter-exchange", "",
                "x-dead-letter-routing-key", deadLetterQueue));
            return null;
        });
    }

    private void markPublished(OutboxRecord record) {
        int updated = jdbc.update("""
            UPDATE durable_queue_outbox
            SET published = TRUE, published_at = now(), claim_id = NULL, claim_until = NULL,
                last_error = NULL
            WHERE id = ? AND claim_id = ? AND published = FALSE
            """, record.id(), record.claimId());
        if (updated != 1) {
            throw new IllegalStateException("Confirmed outbox entry could not be marked published: " + record.id());
        }
        LOGGER.info("Published outbox entry {} after RabbitMQ confirmation", record.id());
    }

    private void releaseForRetry(OutboxRecord record, Exception failure) {
        int delaySeconds = Math.min(MAX_BACKOFF_SECONDS, 1 << Math.min(record.attempts(), 6));
        String error;
        try {
            error = objectMapper.writeValueAsString(Map.of(
                "code", "RABBITMQ_PUBLISH_FAILED",
                "message", safeMessage(failure),
                "attempt", record.attempts(),
                "retryable", true));
        } catch (Exception serializationFailure) {
            throw new IllegalStateException("Could not persist outbox publish error", serializationFailure);
        }
        int updated = jdbc.update("""
            UPDATE durable_queue_outbox
            SET claim_id = NULL, claim_until = NULL,
                available_at = now() + (? * interval '1 second'),
                last_error = ?::jsonb
            WHERE id = ? AND claim_id = ? AND published = FALSE
            """, delaySeconds, error, record.id(), record.claimId());
        if (updated != 1) {
            throw new IllegalStateException("Could not release failed outbox claim " + record.id(), failure);
        }
    }

    private String requiredText(JsonNode payload, String field) {
        JsonNode value = payload.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("Outbox payload is missing " + field);
        }
        return value.asText();
    }

    private String safeMessage(Exception failure) {
        String message = failure.getMessage();
        return message == null ? failure.getClass().getSimpleName() : message.substring(0, Math.min(message.length(), 1000));
    }

    private record OutboxRecord(UUID id, UUID claimId, String payload, int attempts) {}
}
