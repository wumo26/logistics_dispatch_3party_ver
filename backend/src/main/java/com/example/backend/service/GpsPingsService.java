package com.example.backend.service;

import com.example.backend.dao.DriversDAO;
import com.example.backend.dao.GpsPingsDAO;
import com.example.backend.dto.request.GpsPingDTO;
import com.example.backend.entity.GpsPingsEntity;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

@Service
@Transactional
public class GpsPingsService {

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final long SIMULATION_LEASE_SECONDS = 35;

    private record SimulatedLocation(GpsPingDTO ping, Instant expiresAt) {}

    private final GpsPingsDAO gpsPingsDAO;
    private final DriversDAO driversDAO;
    private final AttendanceService attendanceService;
    private final long freshnessMinutes;
    private final long retentionYears;
    private final boolean simulationEnabled;
    private final ConcurrentMap<Long, SimulatedLocation> simulatedLocations = new ConcurrentHashMap<>();

    public GpsPingsService(
            GpsPingsDAO gpsPingsDAO,
            DriversDAO driversDAO,
            AttendanceService attendanceService,
            @Value("${app.gps.freshness-minutes:10}") long freshnessMinutes,
            @Value("${app.gps.retention-years:5}") long retentionYears,
            @Value("${app.gps.simulation-enabled:false}") boolean simulationEnabled
    ) {
        if (freshnessMinutes <= 0) {
            throw new IllegalArgumentException("GPS有效分鐘數必須大於 0");
        }
        if (retentionYears <= 0) {
            throw new IllegalArgumentException("GPS保存年數必須大於 0");
        }
        this.gpsPingsDAO = gpsPingsDAO;
        this.driversDAO = driversDAO;
        this.attendanceService = attendanceService;
        this.freshnessMinutes = freshnessMinutes;
        this.retentionYears = retentionYears;
        this.simulationEnabled = simulationEnabled;
    }

    /**
     * driverId 應由 Controller 從 JWT 的 userId 取得，不接受前端自行指定。
     * timestamp 使用伺服器時間，避免手機時間被修改。
     */
    public GpsPingDTO savePing(Long driverId, GpsPingDTO dto) {
        if (!driversDAO.existsById(driverId)) {
            throw new EntityNotFoundException("找不到司機，ID：" + driverId);
        }
        validateCoordinates(dto);
        if (!attendanceService.isGpsUploadAllowed(driverId)) {
            throw new IllegalArgumentException("目前不是可上傳 GPS 的工作狀態");
        }

        GpsPingsEntity entity = new GpsPingsEntity();
        entity.setDriverId(driverId);
        entity.setLat(dto.getLat());
        entity.setLng(dto.getLng());
        entity.setTimestamp(LocalDateTime.now(TAIPEI));
        return toDTO(gpsPingsDAO.save(entity));
    }

    public GpsPingDTO saveSimulatedPing(Long driverId, GpsPingDTO dto) {
        requireSimulationEnabled();
        GpsPingDTO ping = savePing(driverId, dto);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                SimulatedLocation location = new SimulatedLocation(ping, Instant.now().plusSeconds(SIMULATION_LEASE_SECONDS));
                simulatedLocations.compute(driverId, (id, current) ->
                        current != null && current.ping().getId() > ping.getId() ? current : location);
            }
        });
        return ping;
    }

    public void releaseSimulatedPing(Long driverId) {
        requireSimulationEnabled();
        simulatedLocations.remove(driverId);
    }

    /** GPS 出勤檢查會鎖定並更新出勤狀態，因此沿用類別的讀寫交易。 */
    public Optional<GpsPingDTO> findCurrentSimulatedPosition(Long driverId) {
        if (!simulationEnabled) {
            return Optional.empty();
        }

        Instant now = Instant.now();
        LocalDateTime freshnessCutoff = LocalDateTime.ofInstant(now, TAIPEI).minusMinutes(freshnessMinutes);
        return activeSimulatedPosition(driverId, now, freshnessCutoff)
                .filter(ping -> attendanceService.isGpsUploadAllowed(driverId));
    }

    @Transactional(readOnly = true)
    public GpsPingDTO findLatestByDriver(Long driverId) {
        if (!driversDAO.existsById(driverId)) {
            throw new EntityNotFoundException("找不到司機，ID：" + driverId);
        }
        return gpsPingsDAO.findTopByDriverIdOrderByTimestampDesc(driverId)
                .map(this::toDTO)
                .orElseThrow(() -> new EntityNotFoundException("該司機尚無 GPS 紀錄"));
    }

    /**
     * 提供主管即時地圖或 Dispatch／OSRM 使用的有效目前位置。
     * 只有工作中且最後更新未超過設定分鐘數的座標才可使用。
     */
    public GpsPingDTO findCurrentPosition(Long driverId) {
        if (!driversDAO.existsById(driverId)) {
            throw new EntityNotFoundException("找不到司機，ID：" + driverId);
        }
        if (!attendanceService.isGpsUploadAllowed(driverId)) {
            throw new IllegalArgumentException("司機目前不是可使用即時 GPS 的工作狀態");
        }

        GpsPingDTO latest = findLatestTrackingPosition(driverId)
                .orElseThrow(() -> new EntityNotFoundException("該司機尚無 GPS 紀錄"));
        ensureFresh(latest.getTimestamp(), LocalDateTime.now(TAIPEI));
        return latest;
    }

    /** 跟主管地圖選用同一個位置來源，模擬期間優先採用有效的模擬點。 */
    @Transactional(readOnly = true)
    public Optional<GpsPingDTO> findLatestTrackingPosition(Long driverId) {
        Instant now = Instant.now();
        LocalDateTime freshnessCutoff = LocalDateTime.ofInstant(now, TAIPEI).minusMinutes(freshnessMinutes);
        return activeSimulatedPosition(driverId, now, freshnessCutoff)
                .or(() -> gpsPingsDAO.findTopByDriverIdOrderByTimestampDesc(driverId).map(this::toDTO));
    }

    /** 主管車隊地圖只取得工作中且未過期的司機位置。 */
    public List<GpsPingDTO> findLatestFleetPositions() {
        Instant now = Instant.now();
        LocalDateTime freshnessCutoff = LocalDateTime.ofInstant(now, TAIPEI).minusMinutes(freshnessMinutes);
        simulatedLocations.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
        return gpsPingsDAO.findLatestForEachDriverSince(freshnessCutoff).stream()
                .filter(entity -> attendanceService.isGpsUploadAllowed(entity.getDriverId()))
                .map(entity -> activeSimulatedPosition(entity.getDriverId(), now, freshnessCutoff)
                        .orElseGet(() -> toDTO(entity)))
                .toList();
    }

    private Optional<GpsPingDTO> activeSimulatedPosition(Long driverId, Instant now, LocalDateTime freshnessCutoff) {
        SimulatedLocation simulated = simulatedLocations.get(driverId);
        if (simulated == null || !simulated.expiresAt().isAfter(now)
                || simulated.ping().getTimestamp().isBefore(freshnessCutoff)) {
            return Optional.empty();
        }
        return Optional.of(simulated.ping());
    }

    private void requireSimulationEnabled() {
        if (!simulationEnabled) {
            throw new IllegalArgumentException("目前環境尚未啟用 GPS 模擬。");
        }
    }

    @Transactional(readOnly = true)
    public List<GpsPingDTO> findHistory(Long driverId, LocalDateTime from, LocalDateTime to) {
        if (from == null || to == null) {
            throw new IllegalArgumentException("GPS 查詢起訖時間不能為空");
        }
        if (from.isAfter(to)) {
            throw new IllegalArgumentException("GPS 查詢開始時間不能晚於結束時間");
        }
        return gpsPingsDAO.findAllByDriverIdAndTimestampBetweenOrderByTimestampAsc(driverId, from, to)
                .stream()
                .map(this::toDTO)
                .toList();
    }

    /** 每天凌晨清除超過保存期限的原始GPS軌跡。 */
    @Scheduled(cron = "0 30 2 * * *", zone = "Asia/Taipei")
    public void deleteExpiredPingsOnSchedule() {
        purgeExpiredPings();
    }

    public long purgeExpiredPings() {
        LocalDateTime cutoff = LocalDateTime.now(TAIPEI).minusYears(retentionYears);
        return gpsPingsDAO.deleteByTimestampBefore(cutoff);
    }

    private void validateCoordinates(GpsPingDTO dto) {
        if (dto == null || dto.getLat() == null || dto.getLng() == null) {
            throw new IllegalArgumentException("經緯度不能為空");
        }
        if (!Double.isFinite(dto.getLat()) || dto.getLat() < -90 || dto.getLat() > 90) {
            throw new IllegalArgumentException("緯度必須介於 -90 到 90");
        }
        if (!Double.isFinite(dto.getLng()) || dto.getLng() < -180 || dto.getLng() > 180) {
            throw new IllegalArgumentException("經度必須介於 -180 到 180");
        }
    }

    private void ensureFresh(LocalDateTime timestamp, LocalDateTime now) {
        if (timestamp == null || timestamp.isBefore(now.minusMinutes(freshnessMinutes))) {
            throw new IllegalArgumentException(
                    "司機 GPS 已超過 " + freshnessMinutes + " 分鐘未更新"
            );
        }
    }

    private GpsPingDTO toDTO(GpsPingsEntity entity) {
        GpsPingDTO dto = new GpsPingDTO();
        dto.setId(entity.getId());
        dto.setDriverId(entity.getDriverId());
        dto.setLat(entity.getLat());
        dto.setLng(entity.getLng());
        dto.setTimestamp(entity.getTimestamp());
        return dto;
    }
}
