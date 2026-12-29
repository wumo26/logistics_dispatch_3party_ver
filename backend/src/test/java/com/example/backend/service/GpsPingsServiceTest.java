package com.example.backend.service;

import com.example.backend.dao.DriversDAO;
import com.example.backend.dao.GpsPingsDAO;
import com.example.backend.dto.request.GpsPingDTO;
import com.example.backend.entity.GpsPingsEntity;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GpsPingsServiceTest {

    private static final long DRIVER_ID = 1L;

    private final GpsPingsDAO gpsPings = mock(GpsPingsDAO.class);
    private final DriversDAO drivers = mock(DriversDAO.class);
    private final AttendanceService attendance = mock(AttendanceService.class);

    @Test
    void fleetPrefersCommittedSimulationUntilItIsReleased() {
        List<GpsPingsEntity> savedReports = new ArrayList<>();
        when(gpsPings.save(any(GpsPingsEntity.class))).thenAnswer(invocation -> {
            GpsPingsEntity ping = invocation.getArgument(0);
            ping.setId((long) savedReports.size() + 1L);
            savedReports.add(ping);
            return ping;
        });
        when(gpsPings.findLatestForEachDriverSince(any())).thenAnswer(invocation -> List.of(savedReports.getLast()));
        when(gpsPings.findTopByDriverIdOrderByTimestampDesc(DRIVER_ID))
                .thenAnswer(invocation -> Optional.of(savedReports.getLast()));
        when(drivers.existsById(DRIVER_ID)).thenReturn(true);
        when(attendance.isGpsUploadAllowed(DRIVER_ID)).thenReturn(true);

        GpsPingsService service = service(true);
        TransactionSynchronizationManager.initSynchronization();
        try {
            GpsPingDTO simulated = service.saveSimulatedPing(DRIVER_ID, point(22.62, 120.30));
            GpsPingDTO real = service.savePing(DRIVER_ID, point(22.63, 120.28));
            assertEquals(real.getId(), service.findLatestFleetPositions().getFirst().getId());
            assertTrue(service.findCurrentSimulatedPosition(DRIVER_ID).isEmpty());

            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            assertEquals(simulated.getId(), service.findLatestFleetPositions().getFirst().getId());
            assertEquals(simulated, service.findLatestTrackingPosition(DRIVER_ID).orElseThrow());
            assertEquals(simulated, service.findCurrentPosition(DRIVER_ID));
            assertEquals(simulated, service.findCurrentSimulatedPosition(DRIVER_ID).orElseThrow());
            assertTrue(service.findCurrentSimulatedPosition(DRIVER_ID + 1).isEmpty());

            when(attendance.isGpsUploadAllowed(DRIVER_ID)).thenReturn(false);
            assertTrue(service.findLatestFleetPositions().isEmpty());
            assertTrue(service.findCurrentSimulatedPosition(DRIVER_ID).isEmpty());
            when(attendance.isGpsUploadAllowed(DRIVER_ID)).thenReturn(true);

            service.releaseSimulatedPing(DRIVER_ID);
            assertEquals(real.getId(), service.findLatestFleetPositions().getFirst().getId());
            assertEquals(real.getId(), service.findLatestTrackingPosition(DRIVER_ID).orElseThrow().getId());
            assertTrue(service.findCurrentSimulatedPosition(DRIVER_ID).isEmpty());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void rejectsSimulationWhenOptInIsOff() {
        GpsPingsService service = service(false);
        assertTrue(service.findCurrentSimulatedPosition(DRIVER_ID).isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> service.saveSimulatedPing(DRIVER_ID, point(22.62, 120.30)));
        assertThrows(IllegalArgumentException.class, () -> service.releaseSimulatedPing(DRIVER_ID));
        verifyNoInteractions(gpsPings, drivers, attendance);
    }

    private GpsPingsService service(boolean simulationEnabled) {
        return new GpsPingsService(gpsPings, drivers, attendance, 10, 5, simulationEnabled);
    }

    private GpsPingDTO point(double latitude, double longitude) {
        GpsPingDTO ping = new GpsPingDTO();
        ping.setLat(latitude);
        ping.setLng(longitude);
        return ping;
    }
}
