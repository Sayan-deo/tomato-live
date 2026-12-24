package com.tomato.live.payment.repository;

import com.tomato.live.payment.entity.PaymentEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

public interface PaymentEventRepository
        extends JpaRepository<PaymentEvent, String> {

    @Modifying
    @Query(value = """
            INSERT INTO payment_events (id, order_id, event_type)
            VALUES (:eventId, :orderId, :eventType)
            ON CONFLICT DO NOTHING
            """, nativeQuery = true)
    int claimEvent(
            @Param("eventId") String eventId,
            @Param("orderId") UUID orderId,
            @Param("eventType") String eventType
    );

    @Modifying
    @Query(value = """
            UPDATE payment_events
            SET payment_id = :paymentId
            WHERE id = :eventId
            """, nativeQuery = true)
    int attachPayment(
            @Param("eventId") String eventId,
            @Param("paymentId") UUID paymentId
    );
}
