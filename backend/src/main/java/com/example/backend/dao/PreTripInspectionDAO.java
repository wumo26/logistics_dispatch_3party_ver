package com.example.backend.dao;

import com.example.backend.entity.PreTripInspection;
import org.springframework.data.jpa.repository.JpaRepository;
import java.time.LocalDate;
import java.util.Optional;

public interface PreTripInspectionDAO extends JpaRepository<PreTripInspection, Long> {
    Optional<PreTripInspection> findFirstByDriverIdAndVehicleIdAndWorkDateAndInvalidatedAtIsNullOrderByIdDesc(
            Long driverId, Long vehicleId, LocalDate workDate);
}
