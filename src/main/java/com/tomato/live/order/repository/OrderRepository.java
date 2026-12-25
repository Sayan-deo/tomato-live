package com.tomato.live.order.repository;

import com.tomato.live.order.entity.Order;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    Optional<Order> findByCustomer_IdAndIdempotencyKey(
            UUID customerId,
            String idempotencyKey
    );

    @EntityGraph(attributePaths = {"items", "items.menuItem"})
    Optional<Order> findWithItemsById(UUID id);

    @EntityGraph(attributePaths = {"items", "items.menuItem", "customer", "customer.user", "restaurant", "restaurant.user"})
    Optional<Order> findDetailedById(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") UUID id);
}
