package com.example.backend.service;

import com.example.backend.dao.GpsPingsDAO;
import com.example.backend.dispatch.OsrmClient;
import com.example.backend.dispatch.OsrmRouteResponse;
import com.example.backend.entity.GpsPingsEntity;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GpsDistanceServiceTest {
    private static final long DRIVER = 1L;
    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 6, 9, 0);
    private static final LocalDateTime END = START.plusSeconds(60);
    private static final double LAT = 22.65;
    private static final double LNG = 120.28;
    private static final double METERS_PER_DEGREE = 111_195.0;
    private static final PageRequest PAGE = PageRequest.of(0, 512);
    private final GpsPingsDAO pings = mock(GpsPingsDAO.class);
    private final OsrmClient osrm = mock(OsrmClient.class);
    private final GpsDistanceService service = new GpsDistanceService(pings, osrm);

    @Test
    void livePreviewAccumulatesSmallStepsAcrossReadsWithoutRoutingOrDoubleCounting() {
        var atOneSecond = START.plusSeconds(1);
        var atThreeSeconds = START.plusSeconds(3);
        when(pings.findTrackPointsAfter(DRIVER, START, 0L, atOneSecond, PAGE))
                .thenReturn(List.of(sample(10, 0, 0), sample(11, 1, 5.1)));
        when(pings.findTrackPointsAfter(DRIVER, atOneSecond, 11L, atThreeSeconds, PAGE))
                .thenReturn(List.of(sample(12, 2, 10.2), sample(13, 3, 15.3)));

        assertEquals(0.0, service.liveKilometers(DRIVER, START, atOneSecond));
        assertEquals(0.0153, service.liveKilometers(DRIVER, START, atThreeSeconds), 0.00001);
        assertEquals(0.0153, service.liveKilometers(DRIVER, START, END), 0.00001);
        verify(pings).findTrackPointsAfter(DRIVER, atThreeSeconds, 13L, END, PAGE);
        verifyNoInteractions(osrm);
    }

    @Test
    void skipsNoiseAndImpossibleTeleportAndResetsForANewTrip() {
        when(pings.findTrackPointsAfter(DRIVER, START, 0L, END, PAGE)).thenReturn(List.of(
                sample(10, 0, 0), sample(11, 1, 6), sample(12, 2, -4), sample(13, 3, 5_000),
                sample(14, 4, 3), sample(15, 5, 0)));
        assertEquals(0.0, service.liveKilometers(DRIVER, START, END));

        var newTrip = START.plusDays(1);
        assertNull(service.liveKilometers(DRIVER, newTrip, newTrip.plusSeconds(1)));
        verify(pings).findTrackPointsAfter(DRIVER, newTrip, 0L, newTrip.plusSeconds(1), PAGE);
        verifyNoInteractions(osrm);
    }

    @Test
    void settlementUsesRoadDistanceForSmallStepsInsteadOfDiscardingEveryPing() {
        when(pings.findAllByDriverIdAndTimestampBetweenOrderByTimestampAsc(DRIVER, START, END)).thenReturn(List.of(
                entity(0, 0), entity(1, 5.1), entity(2, 10.2), entity(3, 15.3),
                entity(4, 20.4), entity(5, 25.5), entity(6, 30.6)));
        OsrmRouteResponse.Route road = new OsrmRouteResponse.Route();
        road.setDistance(20);
        when(osrm.route(any(), any())).thenReturn(road);

        var result = service.calculate(DRIVER, START, END);

        assertEquals("COMPLETE", result.getStatus());
        assertEquals(2, result.getAcceptedSegmentCount());
        assertEquals(0.04, result.getKilometers(), 0.00001);
        verify(osrm, times(2)).route(any(), any());
    }

    @Test
    void warehouseReturnDoesNotUseRejectedLastPoint() {
        when(pings.findAllByDriverIdAndTimestampBetweenOrderByTimestampAsc(DRIVER, START, END))
                .thenReturn(List.of(entity(0, 0), entity(1, 20), entity(2, 5_000)));
        OsrmRouteResponse.Route road = new OsrmRouteResponse.Route();
        road.setDistance(24);
        when(osrm.route(any(), any())).thenReturn(road);

        var result = service.calculate(DRIVER, START, END, LAT, LNG, LAT, LNG);

        assertEquals("COMPLETE", result.getStatus());
        assertEquals(2, result.getAcceptedSegmentCount());
        assertEquals(0.048, result.getKilometers(), 0.00001);
        verify(osrm).route(aryEq(new double[]{LNG, LAT}), aryEq(new double[]{LNG, latitude(20)}));
        verify(osrm).route(aryEq(new double[]{LNG, latitude(20)}), aryEq(new double[]{LNG, LAT}));
    }

    private GpsPingsDAO.TrackPoint sample(long id, int seconds, double northMeters) {
        return new Point(id, START.plusSeconds(seconds), latitude(northMeters));
    }

    private GpsPingsEntity entity(int seconds, double northMeters) {
        GpsPingsEntity point = new GpsPingsEntity();
        point.setTimestamp(START.plusSeconds(seconds));
        point.setLat(latitude(northMeters));
        point.setLng(LNG);
        return point;
    }

    private double latitude(double northMeters) {
        return LAT + northMeters / METERS_PER_DEGREE;
    }

    private record Point(long id, LocalDateTime timestamp, double lat) implements GpsPingsDAO.TrackPoint {
        @Override public long getId() { return id; }
        @Override public LocalDateTime getTimestamp() { return timestamp; }
        @Override public Double getLat() { return lat; }
        @Override public Double getLng() { return LNG; }
    }
}
