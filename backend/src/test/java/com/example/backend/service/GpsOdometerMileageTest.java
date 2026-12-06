package com.example.backend.service;

import com.example.backend.constants.RouteStatus;
import com.example.backend.dao.DriversDAO;
import com.example.backend.dao.EmergencyLeaveRequestsDAO;
import com.example.backend.dao.MileageLogsDAO;
import com.example.backend.dao.OrdersDAO;
import com.example.backend.dao.RoutesDAO;
import com.example.backend.dao.VehiclesDAO;
import com.example.backend.dao.WarehousesDAO;
import com.example.backend.dto.request.MileageRequestDTO;
import com.example.backend.dto.respones.MileageLogResponse;
import com.example.backend.entity.DriversEntity;
import com.example.backend.entity.MileageLogsEntity;
import com.example.backend.entity.RoutesEntity;
import com.example.backend.entity.VehiclesEntity;
import com.example.backend.entity.WarehousesEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GpsOdometerMileageTest {
    private static final long DRIVER_ID = 1L;
    private static final long ROUTE_ID = 10L;
    private static final long VEHICLE_ID = 20L;
    private static final long WAREHOUSE_ID = 30L;
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    private final MileageLogsDAO logs = mock(MileageLogsDAO.class);
    private final DriversDAO drivers = mock(DriversDAO.class);
    private final RoutesDAO routes = mock(RoutesDAO.class);
    private final VehiclesDAO vehicles = mock(VehiclesDAO.class);
    private final WarehousesDAO warehouses = mock(WarehousesDAO.class);
    private final GpsDistanceService gps = mock(GpsDistanceService.class);
    private final AttendanceService attendance = mock(AttendanceService.class);
    private final RouteLegMileageService legs = mock(RouteLegMileageService.class);
    private final WarehouseProximityService proximity = mock(WarehouseProximityService.class);
    private final PreTripInspectionService inspection = mock(PreTripInspectionService.class);
    private final VehiclesEntity vehicle = new VehiclesEntity();
    private final MileageLogsService service = new MileageLogsService(
            logs, drivers, routes, mock(OrdersDAO.class), vehicles, attendance,
            new VehicleMileageSettlementService(gps, vehicles, routes, warehouses),
            gps,
            mock(EmergencyLeaveRequestsDAO.class), mock(EmergencyLeaveService.class), proximity, legs,
            mock(MileagePhotoStorageService.class), mock(DispatchVehicleMaintenanceGuard.class), inspection);

    @BeforeEach
    void setUp() {
        DriversEntity driver = new DriversEntity();
        driver.setIsActive(true);
        RoutesEntity route = new RoutesEntity();
        route.setId(ROUTE_ID);
        route.setVehicleId(VEHICLE_ID);
        route.setWarehouseId(WAREHOUSE_ID);
        WarehousesEntity warehouse = new WarehousesEntity();
        warehouse.setLat(22.65);
        warehouse.setLng(120.28);
        vehicle.setId(VEHICLE_ID);
        vehicle.setCumulativeMileageKm(100.75);
        vehicle.setCurrentOdometerKm(8000);

        when(drivers.findById(DRIVER_ID)).thenReturn(Optional.of(driver));
        when(routes.findForDriverOnDateForUpdate(any(LocalDate.class), eq(DRIVER_ID))).thenReturn(Optional.of(route));
        when(routes.findById(ROUTE_ID)).thenReturn(Optional.of(route));
        when(warehouses.findById(WAREHOUSE_ID)).thenReturn(Optional.of(warehouse));
        when(vehicles.findByIdForUpdate(VEHICLE_ID)).thenReturn(Optional.of(vehicle));
        when(vehicles.findById(VEHICLE_ID)).thenReturn(Optional.of(vehicle));
        when(attendance.isGpsUploadAllowed(DRIVER_ID)).thenReturn(true);
        when(logs.save(any(MileageLogsEntity.class))).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void todayPreviewsCumulativeWithAnAssignedVehicleBeforeDeparture() {
        LocalDate today = LocalDate.now(TAIPEI);
        RoutesEntity publishedRoute = new RoutesEntity();
        publishedRoute.setId(ROUTE_ID);
        publishedRoute.setVehicleId(VEHICLE_ID);
        when(routes.findByDateAndDriverIdAndStatusOrderByIdAsc(today, DRIVER_ID, RouteStatus.PUBLISHED))
                .thenReturn(List.of(publishedRoute));

        MileageLogResponse preview = service.findToday(DRIVER_ID).orElseThrow();

        assertEquals(ROUTE_ID, preview.getRouteId());
        assertEquals(VEHICLE_ID, preview.getVehicleId());
        assertEquals(100.75, preview.getVehicleCumulativeMileageKm());
        assertNull(preview.getId());
        assertNull(preview.getStartTime());
        assertNull(preview.getGpsStartOdometerKm());
        verify(logs, never()).save(any());
    }

    @Test
    void departureWithoutReadingRecordsVehicleCumulativeSnapshot() {
        MileageLogResponse started = service.start(DRIVER_ID, null);

        assertEquals(100.75, started.getGpsStartOdometerKm());
        assertEquals("IN_PROGRESS", started.getGpsDistanceStatus());
        assertNotNull(started.getStartTime());
        assertNull(started.getStartOdometer());
        assertNull(started.getGpsEndOdometerKm());
        assertEquals(8000, vehicle.getCurrentOdometerKm());
        verify(inspection).requirePassedForDeparture(DRIVER_ID, ROUTE_ID);
    }

    @Test
    void todayShowsLiveProgressWithoutChangingSettlementOrVehicle() {
        MileageLogsEntity trip = openTrip(100.75);
        when(logs.findByDriverIdAndDate(DRIVER_ID, trip.getDate())).thenReturn(Optional.of(trip));
        when(gps.liveKilometers(eq(DRIVER_ID), eq(trip.getStartTime()), any(LocalDateTime.class))).thenReturn(1.25);

        MileageLogResponse preview = service.findToday(DRIVER_ID).orElseThrow();

        assertEquals(1.25, preview.getLiveDistanceKm());
        assertEquals(102.0, preview.getLiveOdometerKm());
        assertEquals(100.75, preview.getVehicleCumulativeMileageKm());
        assertNull(preview.getGpsDistanceKm());
        assertNull(preview.getGpsEndOdometerKm());
        assertNull(trip.getMileageSettledAt());
        verify(logs, never()).save(any());
    }

    @Test
    void todayKeepsClosedTripMileageSeparateFromLivePreview() {
        MileageLogsEntity trip = openTrip(100.75);
        trip.setEndTime(trip.getStartTime().plusMinutes(20));
        trip.setGpsDistanceKm(2.0);
        trip.setGpsEndOdometerKm(102.75);
        when(logs.findByDriverIdAndDate(DRIVER_ID, trip.getDate())).thenReturn(Optional.of(trip));

        MileageLogResponse closed = service.findToday(DRIVER_ID).orElseThrow();

        assertEquals(2.0, closed.getGpsDistanceKm());
        assertEquals(102.75, closed.getGpsEndOdometerKm());
        assertNull(closed.getLiveDistanceKm());
        assertNull(closed.getLiveOdometerKm());
        verify(gps, never()).liveKilometers(any(), any(), any());
    }

    @Test
    void returnSettlesGpsAndIgnoresReadingFromAnOlderClient() {
        MileageLogsEntity trip = openTrip(100.75);
        when(calculateGps()).thenReturn(new GpsDistanceService.DistanceResult(0.5, 10, 8, "COMPLETE"));
        MileageRequestDTO legacyBody = new MileageRequestDTO();
        legacyBody.setOdometer(9999);

        MileageLogResponse ended = service.end(DRIVER_ID, legacyBody);

        assertEquals(101.25, ended.getGpsEndOdometerKm());
        assertEquals(101.25, ended.getVehicleCumulativeMileageKm());
        assertEquals(0.5, ended.getGpsDistanceKm());
        assertNull(ended.getEndOdometer());
        assertEquals(8001, vehicle.getCurrentOdometerKm());
        verify(proximity).requireWithinWarehouseRadius(eq(DRIVER_ID), eq(ROUTE_ID), eq(trip.getEndTime()));
        verify(legs).recordReturnToWarehouse(trip, trip.getEndTime());
        verify(vehicles, never()).updateCurrentOdometer(VEHICLE_ID, 8000, 9999);
    }

    @Test
    void laterGpsRetryAddsOnlyOnceWithoutOverwritingAnotherAccumulation() {
        MileageLogsEntity trip = openTrip(100.75);
        when(calculateGps()).thenReturn(
                new GpsDistanceService.DistanceResult(null, 1, 0, "INSUFFICIENT_GPS_POINTS"),
                new GpsDistanceService.DistanceResult(1.5, 9, 6, "COMPLETE"));

        MileageLogResponse pending = service.end(DRIVER_ID, null);
        assertNotNull(pending.getEndTime());
        assertEquals("INSUFFICIENT_GPS_POINTS", pending.getGpsDistanceStatus());
        assertNull(pending.getGpsEndOdometerKm());
        assertNull(pending.getMileageSettledAt());
        assertEquals(100.75, vehicle.getCumulativeMileageKm());
        assertEquals(8000, vehicle.getCurrentOdometerKm());

        vehicle.setCumulativeMileageKm(122.75);
        vehicle.setCurrentOdometerKm(8022);
        MileageLogResponse retried = service.recalculate(DRIVER_ID);
        MileageLogResponse repeated = service.recalculate(DRIVER_ID);

        assertEquals(102.25, retried.getGpsEndOdometerKm());
        assertEquals(124.25, repeated.getVehicleCumulativeMileageKm());
        assertEquals(8024, vehicle.getCurrentOdometerKm());
        assertEquals(trip.getMileageSettledAt(), repeated.getMileageSettledAt());
        verify(gps, times(2)).calculate(eq(DRIVER_ID), any(LocalDateTime.class), any(LocalDateTime.class),
                eq(22.65), eq(120.28), eq(22.65), eq(120.28));
    }

    @Test
    void existingManualDepartureCanBeClosedWithoutTypingAnotherReading() {
        MileageLogsEntity trip = openTrip(null);
        trip.setStartOdometer(8000);
        when(calculateGps()).thenReturn(new GpsDistanceService.DistanceResult(5.25, 20, 19, "COMPLETE"));

        MileageLogResponse ended = service.end(DRIVER_ID, new MileageRequestDTO());

        assertEquals(8000, ended.getStartOdometer());
        assertEquals(100.75, ended.getGpsStartOdometerKm());
        assertEquals(106.0, ended.getGpsEndOdometerKm());
        assertEquals(8006, vehicle.getCurrentOdometerKm());
    }

    private GpsDistanceService.DistanceResult calculateGps() {
        return gps.calculate(eq(DRIVER_ID), any(LocalDateTime.class), any(LocalDateTime.class),
                eq(22.65), eq(120.28), eq(22.65), eq(120.28));
    }

    private MileageLogsEntity openTrip(Double gpsStart) {
        MileageLogsEntity trip = new MileageLogsEntity();
        trip.setDriverId(DRIVER_ID);
        trip.setRouteId(ROUTE_ID);
        trip.setVehicleId(VEHICLE_ID);
        trip.setDate(LocalDate.now(TAIPEI));
        trip.setStartTime(LocalDateTime.now(TAIPEI).minusMinutes(30));
        trip.setGpsStartOdometerKm(gpsStart);
        when(logs.findForUpdate(DRIVER_ID, trip.getDate())).thenReturn(Optional.of(trip));
        return trip;
    }
}
