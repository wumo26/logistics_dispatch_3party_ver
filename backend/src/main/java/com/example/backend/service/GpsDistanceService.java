package com.example.backend.service;

import com.example.backend.dao.GpsPingsDAO;
import com.example.backend.dispatch.OsrmClient;
import com.example.backend.dispatch.OsrmRouteResponse;
import com.example.backend.entity.GpsPingsEntity;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;

/** 以相鄰有效 GPS 點累加道路距離，不能用「距離門市減少量」取代。 */
@Service
@Transactional(readOnly = true)
public class GpsDistanceService {

    private static final double MIN_MOVEMENT_METERS = 15.0;
    private static final double MAX_REASONABLE_SPEED_KPH = 160.0;
    private static final double EARTH_RADIUS_METERS = 6_371_000.0;
    private static final int MAX_CACHED_DRIVERS = 256;
    private static final PageRequest TRACK_PAGE = PageRequest.of(0, 512);

    private final GpsPingsDAO gpsPingsDAO;
    private final OsrmClient osrmClient;
    private final LinkedHashMap<Long, LiveTrack> liveTracks = new LinkedHashMap<>(16, 0.75f, true);

    public GpsDistanceService(GpsPingsDAO gpsPingsDAO, OsrmClient osrmClient) {
        this.gpsPingsDAO = gpsPingsDAO;
        this.osrmClient = osrmClient;
    }

    /** 相鄰 GPS 座標直線距離的暫估。只讀新增點，正式結算仍使用道路距離。 */
    public Double liveKilometers(Long driverId, LocalDateTime tripStart, LocalDateTime through) {
        if (through.isBefore(tripStart)) {
            return null;
        }
        LiveTrack live = liveTrack(driverId, tripStart);
        synchronized (live) {
            List<GpsPingsDAO.TrackPoint> page;
            do {
                page = gpsPingsDAO.findTrackPointsAfter(driverId, live.cursorTime, live.cursorId, through, TRACK_PAGE);
                for (var point : page) {
                    Segment segment = live.track.accept(new Sample(point.getTimestamp(), point.getLat(), point.getLng()));
                    if (segment != null) {
                        live.meters += segment.straightMeters();
                    }
                    live.cursorTime = point.getTimestamp();
                    live.cursorId = point.getId();
                }
            } while (page.size() == TRACK_PAGE.getPageSize());
            return live.track.first == null ? null : live.meters / 1000.0;
        }
    }

    private LiveTrack liveTrack(Long driverId, LocalDateTime tripStart) {
        synchronized (liveTracks) {
            LiveTrack current = liveTracks.get(driverId);
            if (current != null && current.tripStart.equals(tripStart)) {
                return current;
            }
            LiveTrack next = new LiveTrack(tripStart);
            liveTracks.put(driverId, next);
            if (liveTracks.size() > MAX_CACHED_DRIVERS) {
                liveTracks.pollFirstEntry();
            }
            return next;
        }
    }

    public DistanceResult calculate(Long driverId, LocalDateTime from, LocalDateTime to) {
        return calculate(driverId, from, to, null, null, null, null);
    }

    public DistanceResult calculate(
            Long driverId,
            LocalDateTime from,
            LocalDateTime to,
            Double startLat,
            Double startLng,
            Double endLat,
            Double endLng
    ) {
        List<GpsPingsEntity> points = gpsPingsDAO
                .findAllByDriverIdAndTimestampBetweenOrderByTimestampAsc(driverId, from, to);
        if (points.size() < 2) {
            return new DistanceResult(null, points.size(), 0, "INSUFFICIENT_GPS_POINTS");
        }

        double totalMeters = 0;
        int acceptedSegments = 0;
        Track track = new Track();
        for (GpsPingsEntity point : points) {
            boolean firstPointPending = track.first == null;
            Segment segment = track.accept(new Sample(point.getTimestamp(), point.getLat(), point.getLng()));
            if (firstPointPending && track.first != null && validCoordinate(startLat, startLng)) {
                Double boundaryMeters = roadDistanceMeters(startLat, startLng, track.first.lat(), track.first.lng());
                if (boundaryMeters != null) {
                    totalMeters += boundaryMeters;
                    acceptedSegments++;
                }
            }
            if (segment != null) {
                OsrmRouteResponse.Route road = osrmClient.route(
                        new double[]{segment.from().lng(), segment.from().lat()},
                        new double[]{segment.to().lng(), segment.to().lat()});
                totalMeters += road.getDistance();
                acceptedSegments++;
            }
        }
        if (track.lastObserved != null && validCoordinate(endLat, endLng)) {
            Double boundaryMeters = roadDistanceMeters(
                    track.lastObserved.lat(), track.lastObserved.lng(), endLat, endLng);
            if (boundaryMeters != null) {
                totalMeters += boundaryMeters;
                acceptedSegments++;
            }
        }
        if (acceptedSegments == 0) {
            return new DistanceResult(null, points.size(), 0, "NO_ACCEPTED_GPS_SEGMENTS");
        }
        return new DistanceResult(totalMeters / 1000.0, points.size(), acceptedSegments, "COMPLETE");
    }

    private Double roadDistanceMeters(double fromLat, double fromLng, double toLat, double toLng) {
        if (haversineMeters(fromLat, fromLng, toLat, toLng) < MIN_MOVEMENT_METERS) {
            return null;
        }
        OsrmRouteResponse.Route road = osrmClient.route(
                new double[]{fromLng, fromLat},
                new double[]{toLng, toLat});
        return road.getDistance();
    }

    private static boolean validCoordinate(Double lat, Double lng) {
        return lat != null && lng != null && Double.isFinite(lat) && Double.isFinite(lng)
                && lat >= -90 && lat <= 90 && lng >= -180 && lng <= 180;
    }

    private static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double latDistance = Math.toRadians(lat2 - lat1);
        double lngDistance = Math.toRadians(lng2 - lng1);
        double a = Math.sin(latDistance / 2) * Math.sin(latDistance / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(lngDistance / 2) * Math.sin(lngDistance / 2);
        double limited = Math.min(a, 1.0);
        return EARTH_RADIUS_METERS * 2 * Math.atan2(Math.sqrt(limited), Math.sqrt(1 - limited));
    }

    private record Sample(LocalDateTime time, Double lat, Double lng) {}

    private record Segment(Sample from, Sample to, double straightMeters) {}

    private static class LiveTrack {
        private final LocalDateTime tripStart;
        private final Track track = new Track();
        private LocalDateTime cursorTime;
        private long cursorId;
        private double meters;

        LiveTrack(LocalDateTime tripStart) {
            this.tripStart = tripStart;
            this.cursorTime = tripStart;
        }
    }

    private static class Track {
        private Sample first;
        private Sample lastObserved;
        private Sample anchor;

        Segment accept(Sample current) {
            if (current.time() == null || !validCoordinate(current.lat(), current.lng())) {
                return null;
            }
            if (lastObserved == null) {
                first = lastObserved = anchor = current;
                return null;
            }
            if (!current.time().isAfter(lastObserved.time())) {
                return null;
            }
            if (tooFast(lastObserved, current, distance(lastObserved, current))) {
                return null;
            }
            double moved = distance(anchor, current);
            if (tooFast(anchor, current, moved)) {
                return null;
            }
            lastObserved = current;
            // 小幅定位偏移不移動距離基準，讓持續的小步移動也能累積成有效分段。
            if (moved < MIN_MOVEMENT_METERS) {
                return null;
            }
            Segment segment = new Segment(anchor, current, moved);
            anchor = current;
            return segment;
        }

        private static double distance(Sample from, Sample to) {
            return haversineMeters(from.lat(), from.lng(), to.lat(), to.lng());
        }

        private static boolean tooFast(Sample from, Sample to, double meters) {
            Duration elapsed = Duration.between(from.time(), to.time());
            double seconds = elapsed.getSeconds() + elapsed.getNano() / 1_000_000_000.0;
            return meters >= MIN_MOVEMENT_METERS && meters * 3.6 > MAX_REASONABLE_SPEED_KPH * seconds;
        }
    }

    public static class DistanceResult {
        private final Double kilometers;
        private final int pointCount;
        private final int acceptedSegmentCount;
        private final String status;

        public DistanceResult(
                Double kilometers,
                int pointCount,
                int acceptedSegmentCount,
                String status
        ) {
            this.kilometers = kilometers;
            this.pointCount = pointCount;
            this.acceptedSegmentCount = acceptedSegmentCount;
            this.status = status;
        }

        public Double getKilometers() {
            return kilometers;
        }

        public int getPointCount() {
            return pointCount;
        }

        public int getAcceptedSegmentCount() {
            return acceptedSegmentCount;
        }

        public String getStatus() {
            return status;
        }
    }
}
