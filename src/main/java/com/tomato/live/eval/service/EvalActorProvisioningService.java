package com.tomato.live.eval.service;

import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.eval.dto.CreateEvalActorsRequest;
import com.tomato.live.eval.dto.CreateEvalActorsResponse;
import com.tomato.live.eval.dto.CreateEvalActorsResponse.CustomerActor;
import com.tomato.live.eval.dto.CreateEvalActorsResponse.MenuItemSummary;
import com.tomato.live.eval.dto.CreateEvalActorsResponse.RestaurantActor;
import com.tomato.live.eval.dto.CreateEvalActorsResponse.RiderActor;
import com.tomato.live.menu.entity.MenuItem;
import com.tomato.live.menu.repository.MenuItemRepository;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.rider.service.RiderGeoService;
import com.tomato.live.security.jwt.JwtService;
import com.tomato.live.user.entity.User;
import com.tomato.live.user.entity.UserRole;
import com.tomato.live.user.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Point;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class EvalActorProvisioningService {

    private static final Logger log =
            LoggerFactory.getLogger(EvalActorProvisioningService.class);

    private final UserRepository userRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final MenuItemRepository menuItemRepository;
    private final JdbcTemplate jdbcTemplate;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final RiderGeoService riderGeoService;

    public EvalActorProvisioningService(
            UserRepository userRepository,
            CustomerRepository customerRepository,
            RestaurantRepository restaurantRepository,
            MenuItemRepository menuItemRepository,
            JdbcTemplate jdbcTemplate,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            RiderGeoService riderGeoService
    ) {
        this.userRepository = userRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.menuItemRepository = menuItemRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.riderGeoService = riderGeoService;
    }

    @Transactional
    public CreateEvalActorsResponse provision(CreateEvalActorsRequest request) {
        String batchId = UUID.randomUUID().toString().substring(0, 8);
        String passwordHash = passwordEncoder.encode("EvalPass-" + UUID.randomUUID());

        double baseLat = request.near().lat();
        double baseLng = request.near().lng();
        int riderCapacity = request.resolvedRiderCapacity();
        Instant now = Instant.now();

        List<CustomerActor> customers = new ArrayList<>();
        for (int i = 0; i < request.customers(); i++) {
            String email = "eval-customer-" + batchId + "-" + i + "@tomato.eval";
            User user = userRepository.save(new User(email, passwordHash, UserRole.CUSTOMER));
            String phone = "9" + String.format("%09d", Math.abs((batchId + i).hashCode()) % 1_000_000_000);
            Customer customer = customerRepository.save(
                    new Customer(user, "Eval Customer " + i, phone)
            );
            String token = jwtService.generateAccessToken(user.getId(), user.getEmail(), UserRole.CUSTOMER);
            customers.add(new CustomerActor(customer.getId(), user.getId(), user.getEmail(), token));
        }

        List<RestaurantActor> restaurants = new ArrayList<>();
        for (int i = 0; i < request.restaurants(); i++) {
            String email = "eval-restaurant-" + batchId + "-" + i + "@tomato.eval";
            User user = userRepository.save(new User(email, passwordHash, UserRole.RESTAURANT));
            double lat = clampLat(baseLat + offsetForIndex(i, 0.0010));
            double lng = clampLng(baseLng + offsetForIndex(i, 0.0012));

            Restaurant restaurant = restaurantRepository.save(
                    new Restaurant(user, "Eval Restaurant " + i, lat, lng)
            );

            MenuItem item1 = menuItemRepository.save(
                    new MenuItem(restaurant, "Eval Burger", new BigDecimal("150.00"))
            );
            MenuItem item2 = menuItemRepository.save(
                    new MenuItem(restaurant, "Eval Pizza", new BigDecimal("250.00"))
            );

            String token = jwtService.generateAccessToken(user.getId(), user.getEmail(), UserRole.RESTAURANT);
            restaurants.add(new RestaurantActor(
                    restaurant.getId(),
                    user.getId(),
                    user.getEmail(),
                    restaurant.getName(),
                    lat,
                    lng,
                    token,
                    List.of(
                            new MenuItemSummary(item1.getId(), item1.getName(), item1.getPrice()),
                            new MenuItemSummary(item2.getId(), item2.getName(), item2.getPrice())
                    )
            ));
        }

        List<RiderActor> riders = new ArrayList<>();
        int riderCount = request.riders();
        // Keep all provisioned riders strictly ordered nearest-first within ~1.8 km
        // of the base point (always inside the 5 km dispatch search radius even for 100 riders).
        double latStep = Math.min(0.0010, 0.015 / Math.max(riderCount, 1));
        double lngStep = Math.min(0.0008, 0.008 / Math.max(riderCount, 1));
        for (int i = 0; i < riderCount; i++) {
            String email = "eval-rider-" + batchId + "-" + i + "@tomato.eval";
            User user = userRepository.save(new User(email, passwordHash, UserRole.RIDER));
            userRepository.flush();

            UUID riderId = UUID.randomUUID();
            double lat = clampLat(baseLat + latStep * (i + 1));
            double lng = clampLng(baseLng + offsetForIndex(i, lngStep));

            jdbcTemplate.update(
                    """
                    INSERT INTO riders (id, user_id, full_name, capacity, current_load, online, last_seen_at)
                    VALUES (?, ?, ?, ?, 0, TRUE, ?)
                    """,
                    riderId,
                    user.getId(),
                    "Eval Rider " + i,
                    riderCapacity,
                    Timestamp.from(now)
            );

            jdbcTemplate.update(
                    """
                    INSERT INTO rider_locations (rider_id, latitude, longitude, recorded_at)
                    VALUES (?, ?, ?, ?)
                    """,
                    riderId,
                    lat,
                    lng,
                    Timestamp.from(now)
            );

            String token = jwtService.generateAccessToken(user.getId(), user.getEmail(), UserRole.RIDER);
            riders.add(new RiderActor(riderId, user.getId(), user.getEmail(), riderCapacity, lat, lng, token));
        }

        if (!riders.isEmpty() && riderGeoService.isEnabled()) {
            Map<UUID, Point> geoPoints = new HashMap<>(riders.size());
            for (RiderActor rider : riders) {
                geoPoints.put(rider.id(), new Point(rider.lng(), rider.lat()));
            }
            runAfterCommit(() -> riderGeoService.upsertLocations(geoPoints));
        }

        return new CreateEvalActorsResponse(customers, restaurants, riders);
    }

    private void runAfterCommit(Runnable action) {
        Runnable safeAction = () -> {
            try {
                action.run();
            } catch (RuntimeException exception) {
                log.warn("Failed to sync provisioned eval riders to Redis GEO", exception);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            safeAction.run();
                        }
                    }
            );
        } else {
            safeAction.run();
        }
    }

    private static double offsetForIndex(int index, double step) {
        if (index == 0) {
            return 0.0;
        }
        int sign = (index % 2 == 0) ? 1 : -1;
        return sign * step * ((index + 1) / 2);
    }

    private static double clampLat(double lat) {
        return Math.max(-85.0, Math.min(85.0, lat));
    }

    private static double clampLng(double lng) {
        return Math.max(-180.0, Math.min(180.0, lng));
    }
}
