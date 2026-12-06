package com.example.backend.service;

import com.example.backend.constants.OrderStatus;
import com.example.backend.constants.RouteStatus;
import com.example.backend.dao.DriversDAO;
import com.example.backend.dao.GpsPingsDAO;
import com.example.backend.dao.MileageLogsDAO;
import com.example.backend.dao.OrdersDAO;
import com.example.backend.dao.RoutesDAO;
import com.example.backend.dao.StoresDAO;
import com.example.backend.dao.VehiclesDAO;
import com.example.backend.dao.WarehousesDAO;
import com.example.backend.dispatch.OsrmClient;
import com.example.backend.dispatch.OsrmRouteResponse;
import com.example.backend.entity.GpsPingsEntity;
import com.example.backend.entity.MileageLogsEntity;
import com.example.backend.entity.OrdersEntity;
import com.example.backend.entity.RoutesEntity;
import com.example.backend.entity.StoresEntity;
import com.example.backend.entity.VehiclesEntity;
import com.example.backend.entity.WarehousesEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RoutePlanLivePathTest {
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final double[] DRIVER_POSITION = {120.301, 22.621};
    private static final double[] NEXT_STORE_POSITION = {120.312, 22.629};
    private static final double[] WAREHOUSE_POSITION = {120.3, 22.6};

    private final RoutesDAO routes = mock(RoutesDAO.class);
    private final OrdersDAO orders = mock(OrdersDAO.class);
    private final WarehousesDAO warehouses = mock(WarehousesDAO.class);
    private final StoresDAO stores = mock(StoresDAO.class);
    private final VehiclesDAO vehicles = mock(VehiclesDAO.class);
    private final GpsPingsDAO gps = mock(GpsPingsDAO.class);
    private final OsrmClient osrm = mock(OsrmClient.class);
    private final MileageLogsDAO mileage = mock(MileageLogsDAO.class);
    private final GpsDistanceService gpsDistance = mock(GpsDistanceService.class);
    private final DriverTasksService driverTasks = new DriverTasksService(mock(DriversDAO.class), routes, orders,
            warehouses, vehicles, stores, mock(PreTripInspectionService.class), mileage);
    private final RoutePlanMetricsService service = new RoutePlanMetricsService(routes, orders, warehouses,
            stores, vehicles, mileage, osrm, mock(FuelPriceService.class),
            gpsDistance, gps, mock(VehicleMaintenanceService.class), driverTasks, 10);

    private final RoutesEntity route = new RoutesEntity();
    private final GpsPingsEntity ping = new GpsPingsEntity();
    private final LocalDateTime now = LocalDateTime.now(TAIPEI);

    @BeforeEach
    void preparePublishedRouteWithOneCompletedStop() {
        route.setId(1L);
        route.setDriverId(2L);
        route.setWarehouseId(3L);
        route.setVehicleId(4L);
        route.setStatus(RouteStatus.PUBLISHED);
        route.setDate(now.toLocalDate());
        when(routes.findById(1L)).thenReturn(Optional.of(route));

        var warehouse = new WarehousesEntity();
        warehouse.setId(3L);
        warehouse.setName("倉庫");
        warehouse.setLat(22.6);
        warehouse.setLng(120.3);
        when(warehouses.findById(3L)).thenReturn(Optional.of(warehouse));
        when(vehicles.findById(4L)).thenReturn(Optional.of(new VehiclesEntity()));

        var nextStore = new StoresEntity();
        nextStore.setId(6L);
        nextStore.setName("下一站");
        nextStore.setLng(NEXT_STORE_POSITION[0]);
        nextStore.setLat(NEXT_STORE_POSITION[1]);
        when(stores.findAllById(any())).thenReturn(List.of(nextStore));

        var completed = new OrdersEntity();
        completed.setId(50L);
        completed.setStoreId(5L);
        completed.setStatus(OrderStatus.COMPLETED);
        var nextOrder = new OrdersEntity();
        nextOrder.setId(60L);
        nextOrder.setStoreId(6L);
        nextOrder.setStatus(OrderStatus.LOADED);
        when(orders.findByRouteIdOrderBySequence(1L)).thenReturn(List.of(completed, nextOrder));

        ping.setDriverId(2L);
        ping.setLng(DRIVER_POSITION[0]);
        ping.setLat(DRIVER_POSITION[1]);
        ping.setTimestamp(now.minusSeconds(2));
        when(gps.findTopByDriverIdOrderByTimestampDesc(2L)).thenReturn(Optional.of(ping));

        var road = new OsrmRouteResponse.Route();
        road.setDistance(1500);
        road.setDuration(180);
        when(osrm.route(any(), any())).thenReturn(road);

        var liveRoad = new OsrmRouteResponse.Route();
        liveRoad.setDistance(900);
        liveRoad.setDuration(120);
        var geometry = new OsrmRouteResponse.Route.Geometry();
        geometry.setCoordinates(new double[][]{DRIVER_POSITION, {120.307, 22.625}, NEXT_STORE_POSITION});
        liveRoad.setGeometry(geometry);
        when(osrm.route(aryEq(DRIVER_POSITION), aryEq(NEXT_STORE_POSITION))).thenReturn(liveRoad);
    }

    @Test
    void todayExposesRoadGeometryFromLatestGpsToFirstUnresolvedStore() {
        var result = service.getMetrics(1L);

        assertEquals(60L, result.getNextOrderId());
        assertEquals(6L, result.getNextStoreId());
        assertEquals("COMPLETE", result.getLiveEtaStatus());
        assertEquals(2.4, result.getRemainingKm(), 0.0001);
        assertNotNull(result.getEstimatedNextArrivalAt());
        assertEquals(ping.getTimestamp(), result.getGpsTimestamp());

        assertEquals(3, result.getNextStopPath().length);
        assertNull(result.getReturnToWarehousePath());
        assertArrayEquals(new double[]{22.621, 120.301}, result.getNextStopPath()[0]);
        assertArrayEquals(new double[]{22.625, 120.307}, result.getNextStopPath()[1]);
        assertArrayEquals(new double[]{22.629, 120.312}, result.getNextStopPath()[2]);
        verify(osrm).route(aryEq(DRIVER_POSITION), aryEq(NEXT_STORE_POSITION));
    }

    @Test
    void gpsJustPastTheFreshnessLimitCannotProduceALivePath() {
        ping.setTimestamp(now.minusMinutes(10).minusSeconds(20));

        var result = service.getMetrics(1L);

        assertEquals("STALE_GPS", result.getLiveEtaStatus());
        assertNull(result.getNextStopPath());
        assertNull(result.getEstimatedNextArrivalAt());
        verify(osrm, never()).route(aryEq(DRIVER_POSITION), aryEq(NEXT_STORE_POSITION));
    }

    @Test
    void anotherDaysPlanDoesNotExposeALivePath() {
        route.setDate(now.toLocalDate().plusDays(1));

        var result = service.getMetrics(1L);

        assertEquals(6L, result.getNextStoreId());
        assertNull(result.getNextStopPath());
    }

    @Test
    void completedDeliveryWithoutMileageStillExposesReturnGeometry() {
        var completed = new OrdersEntity();
        completed.setId(60L);
        completed.setStoreId(6L);
        completed.setStatus(OrderStatus.COMPLETED);
        when(orders.findByRouteIdOrderBySequence(1L)).thenReturn(List.of(completed));
        when(orders.hasDeliveryOutcome(eq(1L), eq(2L), any(), any(), any())).thenReturn(true);
        prepareReturnRoad();

        var result = service.getMetrics(1L);

        assertNull(result.getNextStopPath());
        assertEquals(3L, result.getReturnWarehouseId());
        assertEquals("倉庫", result.getReturnWarehouseName());
        assertArrayEquals(new double[]{22.621, 120.301}, result.getReturnToWarehousePath()[0]);
        assertArrayEquals(new double[]{22.6, 120.3}, result.getReturnToWarehousePath()[2]);
        verify(osrm).route(aryEq(DRIVER_POSITION), aryEq(WAREHOUSE_POSITION));
    }

    @Test
    void withdrawnTripWithNoOrdersStillHasReturnGeometryUntilCheckedIn() {
        route.setStatus(RouteStatus.DRAFT);
        when(orders.findByRouteIdOrderBySequence(1L)).thenReturn(List.of());
        var log = new MileageLogsEntity();
        log.setDriverId(2L);
        log.setRouteId(1L);
        log.setStartTime(now.minusHours(1));
        when(mileage.findByDriverIdAndDate(2L, now.toLocalDate())).thenReturn(Optional.of(log));
        when(gpsDistance.calculate(eq(2L), any(), any(), eq(22.6), eq(120.3), isNull(), isNull()))
                .thenReturn(new GpsDistanceService.DistanceResult(2.0, 2, 1, "COMPLETE"));
        prepareReturnRoad();

        var result = service.getMetrics(1L);

        assertEquals(0.0, result.getPlannedKm());
        assertEquals("RETURNING_TO_WAREHOUSE", result.getLiveEtaStatus());
        assertNotNull(result.getReturnToWarehousePath());
    }

    @Test
    void closedMileagePreventsReturnEvenWhenCompletedDeliveryExists() {
        var completed = new OrdersEntity();
        completed.setId(60L);
        completed.setStoreId(6L);
        completed.setStatus(OrderStatus.COMPLETED);
        when(orders.findByRouteIdOrderBySequence(1L)).thenReturn(List.of(completed));
        when(orders.hasDeliveryOutcome(eq(1L), eq(2L), any(), any(), any())).thenReturn(true);
        var log = new MileageLogsEntity();
        log.setDriverId(2L);
        log.setRouteId(1L);
        log.setStartTime(now.minusHours(1));
        log.setEndTime(now.minusMinutes(2));
        log.setMileageSettledAt(now.minusMinutes(2));
        log.setGpsDistanceKm(2.0);
        when(mileage.findByDriverIdAndDate(2L, now.toLocalDate())).thenReturn(Optional.of(log));
        prepareReturnRoad();

        var result = service.getMetrics(1L);

        assertNull(result.getReturnToWarehousePath());
        assertNull(result.getReturnWarehouseId());
        assertNull(result.getReturnWarehouseName());
    }

    private void prepareReturnRoad() {
        var liveRoad = new OsrmRouteResponse.Route();
        liveRoad.setDistance(800);
        liveRoad.setDuration(140);
        var geometry = new OsrmRouteResponse.Route.Geometry();
        geometry.setCoordinates(new double[][]{DRIVER_POSITION, {120.302, 22.605}, WAREHOUSE_POSITION});
        liveRoad.setGeometry(geometry);
        when(osrm.route(aryEq(DRIVER_POSITION), aryEq(WAREHOUSE_POSITION))).thenReturn(liveRoad);
    }
}
