package com.tomato.live.rider.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.data.redis.domain.geo.GeoShape;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class RiderGeoService {

    private final StringRedisTemplate redisTemplate;
    private final boolean enabled;
    private final String geoKey;

    public RiderGeoService(
            StringRedisTemplate redisTemplate,
            @Value("${riders.geo.enabled:true}") boolean enabled,
            @Value("${riders.geo.key:riders:geo}") String geoKey
    ) {
        this.redisTemplate = redisTemplate;
        this.enabled = enabled;
        this.geoKey = geoKey;
    }

    public record GeoCandidate(UUID riderId, double distanceKm) {
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void upsertLocation(UUID riderId, double latitude, double longitude) {
        if (!enabled) {
            return;
        }
        // Redis GEO uses (x = longitude, y = latitude).
        redisTemplate.opsForGeo().add(
                geoKey,
                new Point(longitude, latitude),
                riderId.toString()
        );
    }

    public void upsertLocations(Map<UUID, Point> locations) {
        if (!enabled || locations == null || locations.isEmpty()) {
            return;
        }
        Map<String, Point> members = new HashMap<>(locations.size());
        for (Map.Entry<UUID, Point> entry : locations.entrySet()) {
            members.put(entry.getKey().toString(), entry.getValue());
        }
        redisTemplate.opsForGeo().add(geoKey, members);
    }

    public void removeRider(UUID riderId) {
        if (!enabled) {
            return;
        }
        redisTemplate.opsForGeo().remove(geoKey, riderId.toString());
    }

    public void removeRiders(List<UUID> riderIds) {
        if (!enabled || riderIds == null || riderIds.isEmpty()) {
            return;
        }
        String[] members = riderIds.stream()
                .map(UUID::toString)
                .toArray(String[]::new);
        redisTemplate.opsForGeo().remove(geoKey, members);
    }

    public List<GeoCandidate> findNearbyRiders(
            double latitude,
            double longitude,
            double radiusKm,
            int limit
    ) {
        if (!enabled) {
            return List.of();
        }

        GeoResults<RedisGeoCommands.GeoLocation<String>> results =
                redisTemplate.opsForGeo().search(
                        geoKey,
                        GeoReference.fromCoordinate(longitude, latitude),
                        GeoShape.byRadius(new Distance(radiusKm, Metrics.KILOMETERS)),
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                                .includeDistance()
                                .sortAscending()
                                .limit(limit)
                );

        if (results == null) {
            return List.of();
        }

        return results.getContent().stream()
                .map(this::toCandidate)
                .filter(candidate -> candidate != null)
                .toList();
    }

    private GeoCandidate toCandidate(
            GeoResult<RedisGeoCommands.GeoLocation<String>> result
    ) {
        if (result == null || result.getContent() == null) {
            return null;
        }
        String member = result.getContent().getName();
        if (member == null) {
            return null;
        }
        try {
            UUID riderId = UUID.fromString(member);
            double distanceKm = result.getDistance() != null
                    ? result.getDistance().getValue()
                    : 0.0;
            return new GeoCandidate(riderId, distanceKm);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
