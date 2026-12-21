package com.tomato.live.order;

import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderItem;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.entity.PaymentStatus;
import com.tomato.live.order.repository.OrderItemRepository;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.user.entity.User;
import com.tomato.live.user.entity.UserRole;
import com.tomato.live.user.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
class OrderPersistenceIntegrationTest {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private RestaurantRepository restaurantRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OrderItemRepository orderItemRepository;

    @Autowired
    private EntityManager entityManager;

    @Test
    void persistsAndReadsOrderWithItemsAndAssociations() {
        String suffix = UUID.randomUUID().toString();

        // 1. Create users (customer user + restaurant owner user)
        User customerUser = userRepository.save(
            new User("customer-" + suffix + "@tomato.live", "bcrypt-hash-customer", UserRole.CUSTOMER)
        );
        User restaurantUser = userRepository.save(
            new User("restaurant-" + suffix + "@tomato.live", "bcrypt-hash-restaurant", UserRole.RESTAURANT)
        );

        // 2. Create customer associated with customerUser
        Customer customer = customerRepository.save(
            new Customer(customerUser, "Aarav Sharma", "+91-9876543210")
        );

        // 3. Create restaurant associated with restaurantUser
        Restaurant restaurant = restaurantRepository.save(
            new Restaurant(restaurantUser, "Spice Route Kitchen", 12.9716, 77.5946)
        );

        // 4 & 5. Create order and add two order items
        OrderItem item1 = new OrderItem("Margherita Pizza", 2, new BigDecimal("299.50"));
        OrderItem item2 = new OrderItem("Garlic Bread", 1, new BigDecimal("149.00"));
        BigDecimal expectedTotal = item1.getLineTotal().add(item2.getLineTotal()); // 748.00

        Order order = new Order(
            customer,
            restaurant,
            expectedTotal,
            "idem-" + suffix,
            12.9750,
            77.6010
        );
        order.addItem(item1);
        order.addItem(item2);

        // 6. Save and force SQL flush + clear persistence context
        Order savedOrder = orderRepository.save(order);
        entityManager.flush();
        entityManager.clear();

        // 7. Read back from database and verify total, metadata, and items
        Order reloadedOrder = orderRepository.findWithItemsById(savedOrder.getId())
            .orElseThrow();

        assertThat(reloadedOrder.getId()).isEqualTo(savedOrder.getId());
        assertThat(reloadedOrder.getStatus()).isEqualTo(OrderStatus.PLACED);
        assertThat(reloadedOrder.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(reloadedOrder.getTotal()).isEqualByComparingTo(new BigDecimal("748.00"));
        assertThat(reloadedOrder.getIdempotencyKey()).isEqualTo("idem-" + suffix);
        assertThat(reloadedOrder.getDeliveryLatitude()).isEqualTo(12.9750);
        assertThat(reloadedOrder.getDeliveryLongitude()).isEqualTo(77.6010);
        assertThat(reloadedOrder.getCreatedAt()).isNotNull();
        assertThat(reloadedOrder.getUpdatedAt()).isNotNull();
        assertThat(reloadedOrder.getCustomer().getId()).isEqualTo(customer.getId());
        assertThat(reloadedOrder.getRestaurant().getId()).isEqualTo(restaurant.getId());

        assertThat(reloadedOrder.getItems())
            .hasSize(2)
            .extracting(OrderItem::getItemName, OrderItem::getQuantity, OrderItem::getUnitPrice)
            .containsExactlyInAnyOrder(
                org.assertj.core.groups.Tuple.tuple("Margherita Pizza", 2, new BigDecimal("299.50")),
                org.assertj.core.groups.Tuple.tuple("Garlic Bread", 1, new BigDecimal("149.00"))
            );

        List<OrderItem> itemsFromRepo = orderItemRepository.findByOrder_Id(savedOrder.getId());
        assertThat(itemsFromRepo).hasSize(2);
    }
}
