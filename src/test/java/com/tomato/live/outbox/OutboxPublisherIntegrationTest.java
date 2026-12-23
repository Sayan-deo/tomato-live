package com.tomato.live.outbox;

import com.tomato.live.dispatch.event.OrderReadyEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@SpringBootTest
class OutboxPublisherIntegrationTest {

    @Autowired
    private OutboxPublisher outboxPublisher;

    @Autowired
    private OutboxService outboxService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${outbox.rabbitmq.tests.enabled:false}")
    private boolean rabbitTestsEnabled;

    @Value("${dispatch.exchange}")
    private String dispatchExchange;

    @Value("${dispatch.queue}")
    private String dispatchQueue;

    @Value("${dispatch.routing-key}")
    private String dispatchRoutingKey;

    @BeforeEach
    void resetOutboxAndQueue() {
        if (!rabbitTestsEnabled) {
            return;
        }
        amqpAdmin.initialize();
        amqpAdmin.purgeQueue(dispatchQueue, true);
        jdbcTemplate.update("DELETE FROM outbox_events");
    }

    @Test
    void publishesPendingEventToRabbitMqAndConfirmsPublication() {
        assumeTrue(rabbitTestsEnabled, "RabbitMQ outbox integration tests disabled in this profile");

        UUID orderId = UUID.randomUUID();
        UUID eventId = outboxService.publishOrderReady(orderId);

        outboxPublisher.publishPendingEvents();

        Message message = rabbitTemplate.receive(dispatchQueue, 5_000);
        assertNotNull(message, "Expected ORDER_READY message in RabbitMQ queue");

        OrderReadyEvent received = deserialize(message);
        assertEquals(eventId, received.eventId());
        assertEquals(orderId, received.orderId());
        assertNotNull(received.occurredAt());

        Map<String, Object> row = fetchOutboxRow(eventId);
        assertNotNull(row.get("published_at"), "published_at should be populated after confirmation");
        assertEquals(1, ((Number) row.get("attempts")).intValue());
    }

    @Test
    void doesNotPublishSameEventAgain() {
        assumeTrue(rabbitTestsEnabled, "RabbitMQ outbox integration tests disabled in this profile");

        UUID orderId = UUID.randomUUID();
        UUID eventId = outboxService.publishOrderReady(orderId);

        outboxPublisher.publishPendingEvents();

        Message first = rabbitTemplate.receive(dispatchQueue, 5_000);
        assertNotNull(first);
        assertEquals(eventId, deserialize(first).eventId());

        // Re-running publisher must not emit a duplicate message
        outboxPublisher.publishPendingEvents();

        Message second = rabbitTemplate.receive(dispatchQueue, 500);
        assertNull(second, "Already-published outbox event must not be published twice");

        Map<String, Object> row = fetchOutboxRow(eventId);
        assertNotNull(row.get("published_at"));
        assertEquals(1, ((Number) row.get("attempts")).intValue());
    }

    @Test
    void retainsEventWhenRabbitMqIsUnavailable() throws IOException {
        assumeTrue(rabbitTestsEnabled, "RabbitMQ outbox integration tests disabled in this profile");

        UUID orderId = UUID.randomUUID();
        UUID eventId = outboxService.publishOrderReady(orderId);

        CachingConnectionFactory unreachableFactory = createUnreachableConnectionFactory();
        try {
            RabbitTemplate unreachableTemplate = new RabbitTemplate(unreachableFactory);
            unreachableTemplate.setMandatory(true);

            OutboxPublisher unavailablePublisher = new OutboxPublisher(
                    jdbcTemplate,
                    unreachableTemplate,
                    transactionTemplate,
                    dispatchExchange,
                    dispatchRoutingKey,
                    50
            );

            unavailablePublisher.publishPendingEvents();
        } finally {
            unreachableFactory.destroy();
        }

        Map<String, Object> row = fetchOutboxRow(eventId);
        assertNull(row.get("published_at"), "Event must remain unpublished when RabbitMQ is unavailable");
        assertEquals(0, ((Number) row.get("attempts")).intValue());
        assertNull(rabbitTemplate.receive(dispatchQueue, 500));
    }

    @Test
    void retriesPendingEventAfterRabbitMqRecovers() throws IOException {
        assumeTrue(rabbitTestsEnabled, "RabbitMQ outbox integration tests disabled in this profile");

        UUID orderId = UUID.randomUUID();
        UUID eventId = outboxService.publishOrderReady(orderId);

        // Phase 1: RabbitMQ unreachable
        CachingConnectionFactory unreachableFactory = createUnreachableConnectionFactory();
        try {
            RabbitTemplate unreachableTemplate = new RabbitTemplate(unreachableFactory);
            unreachableTemplate.setMandatory(true);

            OutboxPublisher unavailablePublisher = new OutboxPublisher(
                    jdbcTemplate,
                    unreachableTemplate,
                    transactionTemplate,
                    dispatchExchange,
                    dispatchRoutingKey,
                    50
            );
            unavailablePublisher.publishPendingEvents();
        } finally {
            unreachableFactory.destroy();
        }

        assertNull(fetchOutboxRow(eventId).get("published_at"));
        assertNull(rabbitTemplate.receive(dispatchQueue, 300));

        // Phase 2: RabbitMQ recovered -> real publisher retries and succeeds
        outboxPublisher.publishPendingEvents();

        Message delivered = rabbitTemplate.receive(dispatchQueue, 5_000);
        assertNotNull(delivered, "Pending event should be delivered once RabbitMQ recovers");

        OrderReadyEvent received = deserialize(delivered);
        assertEquals(eventId, received.eventId());
        assertEquals(orderId, received.orderId());

        Map<String, Object> row = fetchOutboxRow(eventId);
        assertNotNull(row.get("published_at"));
        assertEquals(1, ((Number) row.get("attempts")).intValue());
    }

    @Test
    void multiplePublisherInstancesDoNotClaimSameEventSimultaneously() throws Exception {
        assumeTrue(rabbitTestsEnabled, "RabbitMQ outbox integration tests disabled in this profile");

        UUID eventA = outboxService.publishOrderReady(UUID.randomUUID());
        UUID eventB = outboxService.publishOrderReady(UUID.randomUUID());

        CountDownLatch firstClaimedAndPaused = new CountDownLatch(1);
        CountDownLatch releaseFirstPublisher = new CountDownLatch(1);

        RabbitTemplate pausingTemplate = new RabbitTemplate(rabbitTemplate.getConnectionFactory()) {
            @Override
            public void convertAndSend(
                    String exchange,
                    String routingKey,
                    Object object,
                    MessagePostProcessor messagePostProcessor,
                    CorrelationData correlationData
            ) {
                firstClaimedAndPaused.countDown();
                try {
                    assertTrue(
                            releaseFirstPublisher.await(10, TimeUnit.SECONDS),
                            "Timed out waiting to release first publisher"
                    );
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                super.convertAndSend(exchange, routingKey, object, messagePostProcessor, correlationData);
            }
        };
        pausingTemplate.setMandatory(true);

        // Both publishers claim 1 row per transaction using FOR UPDATE SKIP LOCKED
        OutboxPublisher publisherOne = new OutboxPublisher(
                jdbcTemplate,
                pausingTemplate,
                transactionTemplate,
                dispatchExchange,
                dispatchRoutingKey,
                1
        );
        OutboxPublisher publisherTwo = new OutboxPublisher(
                jdbcTemplate,
                rabbitTemplate,
                transactionTemplate,
                dispatchExchange,
                dispatchRoutingKey,
                1
        );

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> firstRun = pool.submit(publisherOne::publishPendingEvents);
            assertTrue(
                    firstClaimedAndPaused.await(10, TimeUnit.SECONDS),
                    "First publisher should lock and claim the first outbox row"
            );

            // While publisherOne still holds the row lock on eventA, publisherTwo must skip it
            // via FOR UPDATE SKIP LOCKED and immediately claim and publish eventB without blocking.
            Future<?> secondRun = pool.submit(publisherTwo::publishPendingEvents);
            secondRun.get(10, TimeUnit.SECONDS);

            // Now allow publisherOne to finish publishing eventA and commit
            releaseFirstPublisher.countDown();
            firstRun.get(10, TimeUnit.SECONDS);
        } finally {
            releaseFirstPublisher.countDown();
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        Set<UUID> receivedEventIds = new HashSet<>();
        for (int i = 0; i < 2; i++) {
            Message msg = rabbitTemplate.receive(dispatchQueue, 5_000);
            assertNotNull(msg, "Expected message #" + (i + 1));
            assertTrue(
                    receivedEventIds.add(deserialize(msg).eventId()),
                    "Duplicate event published across concurrent publisher instances"
            );
        }

        assertNull(rabbitTemplate.receive(dispatchQueue, 500), "Expected exactly 2 messages total");
        assertEquals(Set.of(eventA, eventB), receivedEventIds);

        assertNotNull(fetchOutboxRow(eventA).get("published_at"));
        assertEquals(1, ((Number) fetchOutboxRow(eventA).get("attempts")).intValue());
        assertNotNull(fetchOutboxRow(eventB).get("published_at"));
        assertEquals(1, ((Number) fetchOutboxRow(eventB).get("attempts")).intValue());
    }

    @Test
    void doesNotMarkUnroutableMessageAsPublished() {
        assumeTrue(rabbitTestsEnabled, "RabbitMQ outbox integration tests disabled in this profile");

        UUID orderId = UUID.randomUUID();
        UUID eventId = outboxService.publishOrderReady(orderId);

        OutboxPublisher unroutablePublisher = new OutboxPublisher(
                jdbcTemplate,
                rabbitTemplate,
                transactionTemplate,
                dispatchExchange,
                "order.unroutable." + UUID.randomUUID(),
                50
        );

        unroutablePublisher.publishPendingEvents();

        Map<String, Object> row = fetchOutboxRow(eventId);
        assertNull(row.get("published_at"), "Unroutable returned message must not be marked published");
        assertEquals(0, ((Number) row.get("attempts")).intValue());
        assertNull(rabbitTemplate.receive(dispatchQueue, 500));
    }

    private OrderReadyEvent deserialize(Message message) {
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        return objectMapper.readValue(body, OrderReadyEvent.class);
    }

    private Map<String, Object> fetchOutboxRow(UUID eventId) {
        return jdbcTemplate.queryForMap(
                "SELECT id, event_type, published_at, attempts FROM outbox_events WHERE id = ?",
                eventId
        );
    }

    private CachingConnectionFactory createUnreachableConnectionFactory() throws IOException {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        CachingConnectionFactory factory = new CachingConnectionFactory("127.0.0.1", unusedPort);
        factory.setUsername("tomato");
        factory.setPassword("tomato_rabbit_password");
        factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        factory.setPublisherReturns(true);
        factory.setConnectionTimeout(500);
        return factory;
    }
}
