package com.example.backend.dao;

import com.example.backend.entity.DeliveryRecordsEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface DeliveryRecordsDAO extends JpaRepository<DeliveryRecordsEntity, Long> {

    interface OrderCompletion {
        Long getOrderId();
        LocalDateTime getDeliveredAt();
    }

    @Query("""
            select record.orderId as orderId, max(record.deliveredAt) as deliveredAt
            from DeliveryRecordsEntity record
            where record.orderId in :orderIds and record.noSignature = false and record.deliveredAt is not null
            group by record.orderId
            """)
    List<OrderCompletion> findOrderCompletionTimes(@Param("orderIds") Collection<Long> orderIds);

    /** 鎖住該訂單最近一次配送紀錄，避免同時完成交貨與無人簽收。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<DeliveryRecordsEntity> findFirstByOrderIdOrderByIdDesc(Long orderId);
}
