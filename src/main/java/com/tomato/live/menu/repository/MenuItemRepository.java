package com.tomato.live.menu.repository;

import com.tomato.live.menu.entity.MenuItem;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface MenuItemRepository
        extends JpaRepository<MenuItem, UUID> {

    List<MenuItem> findByIdInAndRestaurant_Id(
            Collection<UUID> ids,
            UUID restaurantId
    );

    List<MenuItem> findByRestaurant_IdAndAvailableTrue(
            UUID restaurantId
    );
}
