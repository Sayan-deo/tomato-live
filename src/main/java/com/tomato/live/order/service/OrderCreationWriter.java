package com.tomato.live.order.service;

import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.menu.entity.MenuItem;
import com.tomato.live.menu.repository.MenuItemRepository;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderItem;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class OrderCreationWriter {

    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final MenuItemRepository menuItemRepository;
    private final OrderRepository orderRepository;

    public OrderCreationWriter(
            CustomerRepository customerRepository,
            RestaurantRepository restaurantRepository,
            MenuItemRepository menuItemRepository,
            OrderRepository orderRepository
    ) {
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.menuItemRepository = menuItemRepository;
        this.orderRepository = orderRepository;
    }

    @Transactional
    public UUID create(
            UUID customerUserId,
            UUID restaurantId,
            String idempotencyKey,
            String requestHash,
            Double latitude,
            Double longitude,
            List<OrderService.ItemInput> requestedItems
    ) {
        Customer customer = customerRepository.findByUserId(customerUserId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Customer profile not found"
                ));

        Restaurant restaurant = restaurantRepository.findById(restaurantId)
                .filter(Restaurant::isActive)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Active restaurant not found"
                ));

        List<UUID> requestedIds = requestedItems.stream()
                .map(OrderService.ItemInput::menuItemId)
                .toList();

        if (requestedIds.stream().distinct().count() != requestedIds.size()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Duplicate menu item IDs are not allowed"
            );
        }

        List<MenuItem> menuItems =
                menuItemRepository.findByIdInAndRestaurant_Id(
                        requestedIds, restaurantId
                );

        Map<UUID, MenuItem> menuById = new HashMap<>();

        for (MenuItem item : menuItems) {
            if (!item.isAvailable()) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT,
                        "Menu item is unavailable: " + item.getName()
                );
            }
            menuById.put(item.getId(), item);
        }

        if (menuById.size() != requestedIds.size()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "One or more menu items do not belong to this restaurant"
            );
        }

        BigDecimal total = BigDecimal.ZERO.setScale(2);

        Order order = new Order(
                customer,
                restaurant,
                total,
                idempotencyKey,
                latitude,
                longitude
        );

        order.setRequestHash(requestHash);

        for (OrderService.ItemInput input : requestedItems) {
            MenuItem menuItem = menuById.get(input.menuItemId());

            BigDecimal price = menuItem.getPrice()
                    .setScale(2, RoundingMode.UNNECESSARY);

            OrderItem orderItem = new OrderItem(
                    menuItem,
                    menuItem.getName(),
                    input.quantity(),
                    price
            );

            order.addItem(orderItem);

            total = total.add(
                    price.multiply(BigDecimal.valueOf(input.quantity()))
            );
        }

        order.setTotal(total.setScale(2, RoundingMode.UNNECESSARY));

        // Flush here so the unique-key conflict is raised inside this
        // transactional method, before the proxy returns to the caller.
        orderRepository.saveAndFlush(order);

        return order.getId();
    }
}
