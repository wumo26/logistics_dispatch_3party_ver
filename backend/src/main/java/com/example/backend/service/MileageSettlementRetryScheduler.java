package com.example.backend.service;

import com.example.backend.dao.MileageLogsDAO;
import com.example.backend.entity.MileageLogsEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;

/** 定期重試已收車但因 GPS 點不足或 OSRM 暫時失敗而尚未結算的里程。 */
@Service
public class MileageSettlementRetryScheduler {

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    private final MileageLogsDAO mileageLogsDAO;
    private final VehicleMileageSettlementService vehicleMileageSettlementService;
    private final TransactionTemplate transactionTemplate;

    public MileageSettlementRetryScheduler(
            MileageLogsDAO mileageLogsDAO,
            VehicleMileageSettlementService vehicleMileageSettlementService,
            PlatformTransactionManager transactionManager
    ) {
        this.mileageLogsDAO = mileageLogsDAO;
        this.vehicleMileageSettlementService = vehicleMileageSettlementService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Scheduled(cron = "0 */15 * * * *", zone = "Asia/Taipei")
    public void retryUnsettledMileage() {
        for (Long id : mileageLogsDAO.findUnsettledMileageIds()) {
            transactionTemplate.executeWithoutResult(status -> retryOne(id));
        }
    }

    private void retryOne(Long id) {
        MileageLogsEntity mileage = mileageLogsDAO.findByIdForUpdate(id).orElse(null);
        if (mileage == null || mileage.getMileageSettledAt() != null
                || mileage.getEndTime() == null) {
            return;
        }
        vehicleMileageSettlementService.settle(mileage, LocalDateTime.now(TAIPEI));
        mileageLogsDAO.save(mileage);
    }
}
