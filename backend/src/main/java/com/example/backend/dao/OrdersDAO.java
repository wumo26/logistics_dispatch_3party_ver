package com.example.backend.dao;

import com.example.backend.constants.OrderStatus;
import com.example.backend.entity.OrdersEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 訂單的資料存取介面。Spring Data JPA 會建立實作，讓 Service 呼叫這裡的方法。
 * <p>
 * JpaRepository 的兩個型別分別是訂單 Entity 和主鍵型別，並提供 findById、save、delete 等基本操作。
 * 自訂查詢可以由 findBy... 方法名稱產生，也可以在 @Query 裡直接寫 JPQL。
 * JPQL 使用 Entity 和 Java 欄位名稱，Hibernate 再依 Entity 的對應設定轉成 MySQL SQL。
 * 參數註解 {@code @Param("dates")} 會把 Java 方法引數帶入 JPQL 的 {@code :dates}。
 */
@Repository
public interface OrdersDAO extends JpaRepository<OrdersEntity, Long> {

    /**
     * 共用查詢條件。若異常案件的 followUpOrderId 等於目前訂單的 id，且案件還是 OPEN，
     * 就排除這張補送單，讓它先留在異常中心。外層查詢用 orders 當訂單的別名。
     */
    String NOT_HELD_BY_EXCEPTION = " and not exists (select item.id from ExceptionCasesEntity item "
            + "where item.followUpOrderId = orders.id and item.status = com.example.backend.constants.ExceptionStatus.OPEN)";

    /**
     * 用訂單的資料庫主鍵查單筆訂單。Optional 為空代表找不到這個 ID。
     * PESSIMISTIC_WRITE 會在交易內鎖住查到的訂單，避免抵達、交貨等操作同時修改同一筆。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select orders from OrdersEntity orders where orders.id = :id")
    Optional<OrdersEntity> findForUpdate(@Param("id") Long id);

    /**
     * 自動結單使用。找出配送日期早於今天、狀態在 statuses 清單內的訂單。
     * 排除仍待異常中心處理的補送單，依訂單 ID 排序，並鎖住查到的資料供後續更新。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select orders from OrdersEntity orders where orders.deliveryDate < :today "
            + "and orders.status in :statuses" + NOT_HELD_BY_EXCEPTION + " order by orders.id")
    List<OrdersEntity> findExpiredForUpdate(
            @Param("today") LocalDate today,
            @Param("statuses") Collection<OrderStatus> statuses);

    /**
     * 檢查訂單編號是否已存在，有相符的訂單就回傳 true。
     * Spring Data JPA 根據 existsByOrderNumber 產生查詢，供新增或修改訂單時檢查重複編號。
     */
    boolean existsByOrderNumber(String orderNumber);

    /**
     * 找出指定日期、倉庫與狀態下可供排車的訂單，排除仍待異常中心處理的補送單。
     * 編入草稿路線的訂單也可能是 CONFIRMED，因此還要用 routeId is null 確認它尚未編入路線。
     */
    @Query("select orders from OrdersEntity orders where orders.deliveryDate = :deliveryDate "
            + "and orders.status = :status and orders.warehouseId = :warehouseId and orders.routeId is null"
            + NOT_HELD_BY_EXCEPTION)
    List<OrdersEntity> findByDeliveryDateAndStatusAndWarehouseIdAndRouteIdIsNull(
            @Param("deliveryDate") LocalDate deliveryDate, @Param("status") OrderStatus status,
            @Param("warehouseId") Long warehouseId);

    /** 查出指定路線的全部訂單，依 sequence 由小到大排列，也就是配送順序。 */
    List<OrdersEntity> findByRouteIdOrderBySequence(Long routeId);

    /**
     * 查指定路線上屬於 statuses 清單的訂單，依配送順序排列。
     * 看板用這個方法只帶回仍需處理的訂單，已完成或已結案的訂單仍保留原本的路線關聯。
     */
    List<OrdersEntity> findByRouteIdAndStatusInOrderBySequence(
            Long routeId,
            Collection<OrderStatus> statuses
    );

    /** 查出並鎖住指定路線的全部訂單，依訂單 ID 排序，供臨時請假等流程更新路線時使用。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select orders from OrdersEntity orders where orders.routeId = :routeId order by orders.id")
    List<OrdersEntity> findByRouteIdForUpdate(@Param("routeId") Long routeId);

    /** 查指定日期與倉庫下所有尚未編入路線的訂單，涵蓋各種訂單狀態。 */
    List<OrdersEntity> findByDeliveryDateAndWarehouseIdAndRouteIdIsNull(LocalDate date, Long warehouseId);

    /**
     * 查指定日期與倉庫的全部訂單，包含各種狀態及已編入路線的訂單。
     * 呼叫端可以用結果核對前端送來的訂單 ID 是否屬於這一天與這個倉庫。
     */
    List<OrdersEntity> findByDeliveryDateAndWarehouseId(LocalDate deliveryDate, Long warehouseId);

    /** 一次查出 routeIds 清單裡所有路線的訂單，回傳合併的清單。 */
    List<OrdersEntity> findByRouteIdIn(List<Long> routeIds);

    /**
     * 檢查某司機在指定路線上，是否至少有一張指定狀態的訂單已留下配送處理紀錄，
     * 供司機端判斷是否提供回倉路線。
     * EXISTS 用訂單 ID 找關聯紀錄。COALESCE 優先取 handledAt，沒有才用 deliveredAt。
     * 處理時間包含 from 當下、截至 to 之前，有任一筆符合就回傳 true。
     */
    @Query("""
            select (count(orders) > 0) from OrdersEntity orders
            where orders.routeId = :routeId and orders.assignedDriverId = :driverId
              and orders.status in :statuses
              and exists (select record.id from DeliveryRecordsEntity record
                  where record.orderId = orders.id
                    and coalesce(record.handledAt, record.deliveredAt) >= :from
                    and coalesce(record.handledAt, record.deliveredAt) < :to)
            """)
    boolean hasDeliveryOutcome(
            @Param("routeId") Long routeId,
            @Param("driverId") Long driverId,
            @Param("statuses") Collection<OrderStatus> statuses,
            @Param("from") LocalDateTime from,
            @Param("to") LocalDateTime to);

    /**
     * 查調度看板區間內各倉庫的訂單，包含 from 與 to 兩天。
     * 排除仍待異常中心處理的補送單。
     */
    @Query("select orders from OrdersEntity orders where orders.deliveryDate between :from and :to"
            + NOT_HELD_BY_EXCEPTION)
    List<OrdersEntity> findByDeliveryDateBetween(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * 補查 dates 清單中這幾天的完整訂單，排除仍待異常中心處理的補送單。
     * 看板會先找出區間前仍有未結案訂單的日期，再把那些日期傳給這個方法。
     */
    @Query("select orders from OrdersEntity orders where orders.deliveryDate in :dates" + NOT_HELD_BY_EXCEPTION)
    List<OrdersEntity> findByDeliveryDateIn(@Param("dates") Collection<LocalDate> dates);

    /**
     * 找出還有指定狀態訂單的配送日，日期包含 since 當天、截至 before 之前。
     * 排除仍待異常中心處理的補送單。DISTINCT 讓同一天的多張訂單只回傳一個日期。
     */
    @Query("select distinct orders.deliveryDate from OrdersEntity orders " +
            "where orders.deliveryDate >= :since and orders.deliveryDate < :before " +
            "and orders.status in :statuses" + NOT_HELD_BY_EXCEPTION)
    List<LocalDate> findDeliveryDatesWithStatus(
            @Param("since") LocalDate since,
            @Param("before") LocalDate before,
            @Param("statuses") Collection<OrderStatus> statuses);

    /**
     * 找出從 from 當天起最晚的配送日期，供看板決定預設日期範圍。
     * 跳過 excluded 指定的狀態與待異常中心處理的補送單，沒有符合的日期就回傳 null。
     */
    @Query("select max(orders.deliveryDate) from OrdersEntity orders " +
            "where orders.deliveryDate >= :from and orders.status <> :excluded" + NOT_HELD_BY_EXCEPTION)
    LocalDate findLatestDeliveryDate(
            @Param("from") LocalDate from,
            @Param("excluded") OrderStatus excluded);

    /**
     * 查指定日期、倉庫與狀態下，屬於 storeIds 這些門市且尚未編入路線的訂單。
     * Spring Data JPA 會依方法名稱的 And、StoreIdIn 和 RouteIdIsNull 組合查詢條件。
     */
    List<OrdersEntity> findByDeliveryDateAndStatusAndWarehouseIdAndStoreIdInAndRouteIdIsNull
    (
            LocalDate deliveryDate,
            OrderStatus status,
            Long warehouseId,
            Collection<Long> storeIds
    );
}
