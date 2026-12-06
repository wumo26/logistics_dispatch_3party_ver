package com.example.backend.service;

import com.example.backend.constants.RouteStatus;
import com.example.backend.constants.OrderStatus;
import com.example.backend.constants.EmergencyLeaveStatus;
import com.example.backend.dao.DriversDAO;
import com.example.backend.dao.EmergencyLeaveRequestsDAO;
import com.example.backend.dao.MileageLogsDAO;
import com.example.backend.dao.OrdersDAO;
import com.example.backend.dao.RoutesDAO;
import com.example.backend.dao.VehiclesDAO;
import com.example.backend.dto.request.MileageRequestDTO;
import com.example.backend.dto.respones.MileageLogResponse;
import com.example.backend.entity.DriversEntity;
import com.example.backend.entity.MileageLogsEntity;
import com.example.backend.entity.RoutesEntity;
import com.example.backend.entity.VehiclesEntity;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

@Service
@Transactional
public class MileageLogsService {

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    private final MileageLogsDAO mileageLogsDAO;
    private final DriversDAO driversDAO;
    private final RoutesDAO routesDAO;
    private final OrdersDAO ordersDAO;
    private final VehiclesDAO vehiclesDAO;
    private final AttendanceService attendanceService;
    private final VehicleMileageSettlementService vehicleMileageSettlementService;
    private final GpsDistanceService gpsDistanceService;
    private final EmergencyLeaveRequestsDAO emergencyLeaveRequestsDAO;
    private final EmergencyLeaveService emergencyLeaveService;
    private final WarehouseProximityService warehouseProximityService;
    private final RouteLegMileageService routeLegMileageService;
    private final MileagePhotoStorageService mileagePhotoStorageService;
    private final DispatchVehicleMaintenanceGuard maintenanceGuard;
    private final PreTripInspectionService preTripInspectionService;

    public MileageLogsService(
            MileageLogsDAO mileageLogsDAO,
            DriversDAO driversDAO,
            RoutesDAO routesDAO,
            OrdersDAO ordersDAO,
            VehiclesDAO vehiclesDAO,
            AttendanceService attendanceService,
            VehicleMileageSettlementService vehicleMileageSettlementService,
            GpsDistanceService gpsDistanceService,
            EmergencyLeaveRequestsDAO emergencyLeaveRequestsDAO,
            EmergencyLeaveService emergencyLeaveService,
            WarehouseProximityService warehouseProximityService,
            RouteLegMileageService routeLegMileageService,
            MileagePhotoStorageService mileagePhotoStorageService,
            DispatchVehicleMaintenanceGuard maintenanceGuard,
            PreTripInspectionService preTripInspectionService
    ) {
        this.mileageLogsDAO = mileageLogsDAO;
        this.driversDAO = driversDAO;
        this.routesDAO = routesDAO;
        this.ordersDAO = ordersDAO;
        this.vehiclesDAO = vehiclesDAO;
        this.attendanceService = attendanceService;
        this.vehicleMileageSettlementService = vehicleMileageSettlementService;
        this.gpsDistanceService = gpsDistanceService;
        this.emergencyLeaveRequestsDAO = emergencyLeaveRequestsDAO;
        this.emergencyLeaveService = emergencyLeaveService;
        this.warehouseProximityService = warehouseProximityService;
        this.routeLegMileageService = routeLegMileageService;
        this.mileagePhotoStorageService = mileagePhotoStorageService;
        this.maintenanceGuard = maintenanceGuard;
        this.preTripInspectionService = preTripInspectionService;
    }

    public MileageLogResponse start(Long driverId, MileageRequestDTO request) {
        LocalDateTime now = LocalDateTime.now(TAIPEI);
        LocalDate today = now.toLocalDate();
        requireActiveDriver(driverId);

        // 與撤回共用路線鎖，檢查必須屬於目前的人、車與版本。
        RoutesEntity route = routesDAO.findForDriverOnDateForUpdate(today, driverId)
                .orElseThrow(() -> new IllegalArgumentException("今天沒有配送任務，不能登記出車里程"));
        preTripInspectionService.requirePassedForDeparture(driverId, route.getId());
        if (route.getVehicleId() == null) {
            throw new IllegalStateException("已發布路線尚未指派車輛");
        }
        if (!attendanceService.isGpsUploadAllowed(driverId)) {
            throw new IllegalArgumentException("請先完成上班打卡，且不可在休息或下班狀態開始出車");
        }
        if (mileageLogsDAO.findForUpdate(driverId, today).isPresent()) {
            throw new IllegalArgumentException("今天已經登記過出車里程");
        }
        if (!mileageLogsDAO.findOpenByVehicleForUpdate(route.getVehicleId()).isEmpty()) {
            throw new IllegalArgumentException("這台車仍有其他司機尚未結束的里程，請完成交接後再出車");
        }
        VehiclesEntity vehicle = vehiclesDAO.findByIdForUpdate(route.getVehicleId())
                .orElseThrow(() -> new EntityNotFoundException("找不到已發布路線的車輛，ID：" + route.getVehicleId()));
        Integer requestedOdometer = request == null ? null : request.getOdometer();
        boolean initialOdometer = requestedOdometer != null && vehicle.getCurrentOdometerKm() == null;
        if (initialOdometer) {
            vehicle.setCurrentOdometerKm(requestedOdometer);
        } else if (requestedOdometer != null && !requestedOdometer.equals(vehicle.getCurrentOdometerKm())) {
            throw new IllegalArgumentException("出車總里程必須與系統車輛總里程一致，目前為 "
                    + vehicle.getCurrentOdometerKm() + " km");
        }
        // 出車前再用最新實際里程及剩餘路程檢查保養門檻。
        maintenanceGuard.assertCanStart(route, vehicle);
        if (initialOdometer) vehiclesDAO.save(vehicle);

        MileageLogsEntity mileage = new MileageLogsEntity();
        mileage.setDriverId(driverId);
        mileage.setRouteId(route.getId());
        mileage.setVehicleId(route.getVehicleId());
        mileage.setDate(today);
        if (requestedOdometer == null) {
            mileage.setGpsStartOdometerKm(VehicleMileageSettlementService.cumulativeKilometers(vehicle));
        } else {
            mileage.setStartOdometer(requestedOdometer);
        }
        mileage.setStartTime(now);
        mileage.setGpsDistanceStatus("IN_PROGRESS");
        return toResponse(mileageLogsDAO.save(mileage));
    }

    public MileageLogResponse end(Long driverId, MileageRequestDTO request) {
        LocalDateTime now = LocalDateTime.now(TAIPEI);

        // 確認司機存在且目前仍在職
        requireActiveDriver(driverId);

        MileageLogsEntity mileage =
                mileageLogsDAO.findForUpdate(driverId, now.toLocalDate())
                        .orElseThrow(() ->
                                new IllegalArgumentException("今天尚未登記出車里程"));

        if (mileage.getEndTime() != null || mileage.getEndOdometer() != null) {
            throw new IllegalArgumentException("今天已經登記過收車里程");
        }

        if (mileage.getStartTime() == null) {
            throw new IllegalStateException("里程紀錄缺少出車資料，無法登記收車里程");
        }

        Integer requestedOdometer = request == null ? null : request.getOdometer();
        boolean manualReading = mileage.getGpsStartOdometerKm() == null
                && mileage.getStartOdometer() != null && requestedOdometer != null;
        if (manualReading && requestedOdometer < mileage.getStartOdometer()) {
            throw new IllegalArgumentException("收車里程不能小於出車里程");
        }

        boolean withdrawn = mileage.getRouteId() != null && routesDAO.findById(mileage.getRouteId())
                .map(route -> route.getStatus() == RouteStatus.DRAFT)
                .orElse(false);
        List<String> unfinishedOrders = ordersDAO.findByRouteIdOrderBySequence(mileage.getRouteId())
                .stream()
                .filter(order -> !withdrawn || order.getStatus().isInDriverCustody())
                // FAILED 也算結束：倉庫點交不符的單今天不出貨，已改由明日補送單處理
                .filter(order -> order.getStatus() != OrderStatus.COMPLETED
                        && order.getStatus() != OrderStatus.NO_SIGNATURE
                        && order.getStatus() != OrderStatus.FAILED)
                .map(order -> order.getOrderNumber() + "(" + order.getStatus() + ")")
                .toList();
        boolean approvedEmergencyHandover = emergencyLeaveRequestsDAO
                .existsByDriverIdAndWorkDateAndRouteIdAndStatus(
                        driverId, now.toLocalDate(), mileage.getRouteId(), EmergencyLeaveStatus.APPROVED);
        if (!unfinishedOrders.isEmpty() && !approvedEmergencyHandover) {
            throw new IllegalArgumentException(
                    "仍有任務尚未確認到貨或無人簽收，不能結束里程："
                            + String.join("、", unfinishedOrders));
        }

        warehouseProximityService.requireWithinWarehouseRadius(
                driverId, mileage.getRouteId(), now);

        mileage.setEndTime(now);
        routeLegMileageService.recordReturnToWarehouse(mileage, now);
        if (manualReading) {
            mileage.setEndOdometer(requestedOdometer);
            mileage.setActualDistanceKm(requestedOdometer - mileage.getStartOdometer());
            int updatedVehicles = vehiclesDAO.updateCurrentOdometer(
                    mileage.getVehicleId(), mileage.getStartOdometer(), requestedOdometer);
            if (updatedVehicles != 1) {
                throw new IllegalStateException("車輛總里程已變更，請重新確認儀表板讀數");
            }
        } else if (mileage.getGpsStartOdometerKm() == null) {
            // 上線前已登記出車的趟次，可保留原讀數並改由 GPS 完成收車。
            VehiclesEntity vehicle = vehiclesDAO.findByIdForUpdate(mileage.getVehicleId())
                    .orElseThrow(() -> new EntityNotFoundException("找不到里程紀錄綁定的車輛"));
            mileage.setGpsStartOdometerKm(VehicleMileageSettlementService.cumulativeKilometers(vehicle));
        }
        vehicleMileageSettlementService.settle(mileage, now);
        emergencyLeaveService.finalizeApprovedHandover(
                driverId, now.toLocalDate(), mileage.getRouteId(), now);

        return toResponse(mileageLogsDAO.save(mileage));
    }

    /** 獨立上傳出車里程照片，不改變既有 JSON 里程 API。 */
    public MileageLogResponse attachStartPhoto(Long driverId, MultipartFile photo) {
        MileageLogsEntity mileage = mileageLogsDAO.findForUpdate(driverId, LocalDate.now(TAIPEI))
                .orElseThrow(() -> new IllegalArgumentException("今天尚未登記出車里程"));
        if (mileage.getStartMileagePhotoUrl() != null) {
            throw new IllegalArgumentException("今天已上傳出車里程照片");
        }
        mileage.setStartMileagePhotoUrl(mileagePhotoStorageService.store(photo));
        mileage.setStartMileagePhotoRecordedAt(LocalDateTime.now(TAIPEI));
        return toResponse(mileageLogsDAO.save(mileage));
    }

    /** 獨立上傳收車里程照片，不改變既有 JSON 里程 API。 */
    public MileageLogResponse attachEndPhoto(Long driverId, MultipartFile photo) {
        MileageLogsEntity mileage = mileageLogsDAO.findForUpdate(driverId, LocalDate.now(TAIPEI))
                .orElseThrow(() -> new IllegalArgumentException("今天尚未登記出車里程"));
        if (mileage.getEndTime() == null) {
            throw new IllegalArgumentException("請先登記收車里程後再上傳照片");
        }
        if (mileage.getEndMileagePhotoUrl() != null) {
            throw new IllegalArgumentException("今天已上傳收車里程照片");
        }
        mileage.setEndMileagePhotoUrl(mileagePhotoStorageService.store(photo));
        mileage.setEndMileagePhotoRecordedAt(LocalDateTime.now(TAIPEI));
        return toResponse(mileageLogsDAO.save(mileage));
    }

    /** GPS 或 OSRM 暫時失敗時，可由本人重新計算；已成功結算者不會重複累加。 */
    public MileageLogResponse recalculate(Long driverId) {
        LocalDate today = LocalDate.now(TAIPEI);
        requireActiveDriver(driverId);
        MileageLogsEntity mileage = mileageLogsDAO.findForUpdate(driverId, today)
                .orElseThrow(() -> new IllegalArgumentException("今天尚未登記出車里程"));
        if (mileage.getEndTime() == null) {
            throw new IllegalArgumentException("尚未登記收車，不能重新計算里程");
        }
        vehicleMileageSettlementService.settle(mileage, LocalDateTime.now(TAIPEI));
        return toResponse(mileageLogsDAO.save(mileage));
    }

    @Transactional(readOnly = true)
    public Optional<MileageLogResponse> findToday(Long driverId) {
        requireActiveDriver(driverId);
        LocalDateTime now = LocalDateTime.now(TAIPEI);
        LocalDate today = now.toLocalDate();
        return mileageLogsDAO.findByDriverIdAndDate(driverId, today)
                .map(mileage -> toTodayResponse(mileage, now))
                .or(() -> routesDAO.findByDateAndDriverIdAndStatusOrderByIdAsc(today, driverId, RouteStatus.PUBLISHED)
                        .stream().filter(route -> route.getVehicleId() != null)
                        .findFirst().flatMap(route -> vehiclesDAO.findById(route.getVehicleId())
                                .map(vehicle -> departureMileagePreview(driverId, today, route, vehicle))));
    }

    private MileageLogResponse toTodayResponse(MileageLogsEntity mileage, LocalDateTime now) {
        MileageLogResponse response = toResponse(mileage);
        if (mileage.getStartTime() == null || mileage.getEndTime() != null) {
            return response;
        }
        Double distance = gpsDistanceService.liveKilometers(mileage.getDriverId(), mileage.getStartTime(), now);
        if (distance == null) {
            return response;
        }
        response.setLiveDistanceKm(distance);
        Double start = response.getGpsStartOdometerKm();
        if (start == null) {
            start = response.getStartOdometer() == null ? response.getVehicleCumulativeMileageKm()
                    : response.getStartOdometer().doubleValue();
        }
        if (start != null) {
            response.setLiveOdometerKm(start + distance);
        }
        return response;
    }

    private MileageLogResponse departureMileagePreview(
            Long driverId, LocalDate today, RoutesEntity route, VehiclesEntity vehicle) {
        MileageLogResponse response = new MileageLogResponse();
        response.setDriverId(driverId);
        response.setDate(today);
        response.setRouteId(route.getId());
        response.setVehicleId(route.getVehicleId());
        response.setVehicleCumulativeMileageKm(VehicleMileageSettlementService.cumulativeKilometers(vehicle));
        return response;
    }

    private DriversEntity requireActiveDriver(Long driverId) {
        DriversEntity driver = driversDAO.findById(driverId)
                .orElseThrow(() -> new EntityNotFoundException("找不到司機，ID：" + driverId));
        if (!Boolean.TRUE.equals(driver.getIsActive())) {
            throw new IllegalArgumentException("司機帳號目前未啟用");
        }
        return driver;
    }

    private MileageLogResponse toResponse(MileageLogsEntity mileage) {
        Integer actualDistance = mileage.getActualDistanceKm();
        Long actualDurationMinutes = null;
        if (actualDistance == null && mileage.getStartOdometer() != null && mileage.getEndOdometer() != null
                && mileage.getEndOdometer() >= mileage.getStartOdometer()) {
            actualDistance = mileage.getEndOdometer() - mileage.getStartOdometer();
        }
        if (mileage.getStartTime() != null && mileage.getEndTime() != null) {
            actualDurationMinutes = Duration.between(
                    mileage.getStartTime(), mileage.getEndTime()).toMinutes();
        }
        MileageLogResponse response = new MileageLogResponse();
        response.setId(mileage.getId());
        response.setDriverId(mileage.getDriverId());
        response.setRouteId(mileage.getRouteId());
        response.setVehicleId(mileage.getVehicleId());
        response.setDate(mileage.getDate());
        response.setStartOdometer(mileage.getStartOdometer());
        response.setEndOdometer(mileage.getEndOdometer());
        response.setGpsStartOdometerKm(mileage.getGpsStartOdometerKm());
        response.setGpsEndOdometerKm(mileage.getGpsEndOdometerKm());
        response.setStartMileagePhotoUrl(mileage.getStartMileagePhotoUrl());
        response.setEndMileagePhotoUrl(mileage.getEndMileagePhotoUrl());
        response.setStartTime(mileage.getStartTime());
        response.setEndTime(mileage.getEndTime());
        response.setActualDistance(actualDistance);
        response.setActualDurationMinutes(actualDurationMinutes);
        response.setGpsDistanceKm(mileage.getGpsDistanceKm());
        response.setGpsDistanceStatus(mileage.getGpsDistanceStatus());
        response.setMileageSettledAt(mileage.getMileageSettledAt());
        if (mileage.getVehicleId() != null) {
            vehiclesDAO.findById(mileage.getVehicleId()).ifPresent(vehicle -> {
                response.setVehicleCurrentOdometerKm(vehicle.getCurrentOdometerKm());
                response.setVehicleCumulativeMileageKm(vehicle.getCumulativeMileageKm());
            });
        }
        return response;
    }
}
