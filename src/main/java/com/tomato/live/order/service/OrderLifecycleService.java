package com.tomato.live.order.service;

import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.order.dto.OrderLifecycleResponse;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderEvent;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.entity.PaymentStatus;
import com.tomato.live.order.repository.OrderEventRepository;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.outbox.OutboxService;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.tracking.service.TrackingEventPublisher;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@Service
public class OrderLifecycleService {

    private final OrderRepository orderRepository;
    private final OrderEventRepository orderEventRepository;
    private final RestaurantRepository restaurantRepository;
    private final CustomerRepository customerRepository;
    private final OutboxService outboxService;
    private final TrackingEventPublisher trackingEventPublisher;

    public OrderLifecycleService(
            OrderRepository orderRepository,
            OrderEventRepository orderEventRepository,
            RestaurantRepository restaurantRepository,
            CustomerRepository customerRepository,
            OutboxService outboxService,
            TrackingEventPublisher trackingEventPublisher
    ) {
        this.orderRepository = orderRepository;
        this.orderEventRepository = orderEventRepository;
        this.restaurantRepository = restaurantRepository;
        this.customerRepository = customerRepository;
        this.outboxService = outboxService;
        this.trackingEventPublisher = trackingEventPublisher;
    }

    @Transactional
    public OrderLifecycleResponse updateRestaurantStatus(
            UUID restaurantUserId,
            UUID orderId,
            OrderStatus requestedStatus
    ) {
        Restaurant restaurant = restaurantRepository
                .findByUserId(restaurantUserId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "No restaurant is associated with this account"
                ));

        if (!restaurant.isActive()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Inactive restaurants cannot update orders"
            );
        }

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Order not found"
                ));

        if (!order.getRestaurant().getId().equals(restaurant.getId())) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You do not own this order"
            );
        }

        OrderStatus currentStatus = order.getStatus();

        if (requestedStatus == OrderStatus.ACCEPTED) {
            if (currentStatus != OrderStatus.PLACED) {
                throw conflict("Only placed orders can be accepted");
            }

            if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                throw conflict("Order cannot be accepted before payment succeeds");
            }
        } else if (requestedStatus == OrderStatus.READY) {
            if (currentStatus != OrderStatus.ACCEPTED) {
                throw conflict("Only accepted orders can be marked ready");
            }
        } else {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Restaurant can only set status to ACCEPTED or READY"
            );
        }

        order.setStatus(requestedStatus);

        if (requestedStatus == OrderStatus.READY) {
            outboxService.publishOrderReady(order.getId());
        }

        orderEventRepository.save(new OrderEvent(
                order.getId(),
                requestedStatus.name(),
                "Restaurant changed order status from "
                        + currentStatus + " to " + requestedStatus
        ));

        orderRepository.flush();
        trackingEventPublisher.publishOrderUpdateAfterCommit(order.getId());

        return OrderLifecycleResponse.from(order);
    }

    @Transactional
    public OrderLifecycleResponse cancelCustomerOrder(
            UUID customerUserId,
            UUID orderId
    ) {
        UUID customerId = customerRepository.findByUserId(customerUserId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "No customer profile is associated with this account"
                ))
                .getId();

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Order not found"
                ));

        if (!order.getCustomer().getId().equals(customerId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You do not own this order"
            );
        }

        if (order.getStatus() != OrderStatus.PLACED) {
            throw conflict("Orders can only be cancelled before restaurant acceptance");
        }

        if (order.getPaymentStatus() == PaymentStatus.SUCCEEDED) {
            throw conflict(
                    "Paid orders cannot be cancelled through this endpoint; refund handling is required"
            );
        }

        order.setStatus(OrderStatus.CANCELLED);

        orderEventRepository.save(new OrderEvent(
                order.getId(),
                "CANCELLED",
                "Customer cancelled the order before restaurant acceptance"
        ));

        orderRepository.flush();
        trackingEventPublisher.publishOrderUpdateAfterCommit(order.getId());

        return OrderLifecycleResponse.from(order);
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
