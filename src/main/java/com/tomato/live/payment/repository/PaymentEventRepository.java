package com.tomato.live.payment.repository;

import com.tomato.live.payment.entity.PaymentEvent;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentEventRepository
        extends JpaRepository<PaymentEvent, String> {
}
