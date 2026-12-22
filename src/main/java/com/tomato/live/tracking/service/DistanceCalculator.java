package com.tomato.live.tracking.service;

import org.springframework.stereotype.Component;

@Component
public class DistanceCalculator {

    private static final double EARTH_RADIUS_KM = 6371.0088;

    public double haversineKm(
            double lat1, double lon1,
            double lat2, double lon2) {

        double latDistance = Math.toRadians(lat2 - lat1);
        double lonDistance = Math.toRadians(lon2 - lon1);

        double a = Math.sin(latDistance / 2) * Math.sin(latDistance / 2)
                + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2))
                * Math.sin(lonDistance / 2)
                * Math.sin(lonDistance / 2);

        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));

        return EARTH_RADIUS_KM * c;
    }

    public int estimateMinutes(double distanceKm, double averageSpeedKmh) {
        if (distanceKm <= 0) {
            return 0;
        }

        if (averageSpeedKmh <= 0) {
            throw new IllegalArgumentException(
                    "Average speed must be greater than zero");
        }

        return Math.max(1, (int) Math.ceil(
                distanceKm / averageSpeedKmh * 60.0));
    }
}
