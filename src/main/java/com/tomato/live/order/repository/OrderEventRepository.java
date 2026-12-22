package com.tomato.live.order.repository;

import com.tomato.live.order.entity.OrderEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface OrderEventRepository
        extends JpaRepository<OrderEvent, UUID> {
}
