package com.example.backend.dao;

import com.example.backend.entity.GpsPingsEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface GpsPingsDAO extends JpaRepository<GpsPingsEntity, Long> {

    Optional<GpsPingsEntity> findTopByDriverIdOrderByTimestampDesc(Long driverId);

    @Query("""
            select p from GpsPingsEntity p
            where p.driverId = :driverId and p.timestamp between :from and :to
            order by p.timestamp, p.id
            """)
    List<GpsPingsEntity> findAllByDriverIdAndTimestampBetweenOrderByTimestampAsc(
            @Param("driverId") Long driverId,
            @Param("from") LocalDateTime from,
            @Param("to") LocalDateTime to
    );

    interface TrackPoint {
        long getId();
        LocalDateTime getTimestamp();
        Double getLat();
        Double getLng();
    }

    @Query("""
            select p.id as id, p.timestamp as timestamp, p.lat as lat, p.lng as lng
            from GpsPingsEntity p
            where p.driverId = :driverId and p.timestamp between :cursorTime and :through
              and (p.timestamp > :cursorTime or p.id > :cursorId)
            order by p.timestamp, p.id
            """)
    List<TrackPoint> findTrackPointsAfter(@Param("driverId") Long driverId,
            @Param("cursorTime") LocalDateTime cursorTime, @Param("cursorId") long cursorId,
            @Param("through") LocalDateTime through, Pageable limit);

    @Query("""
            select g from GpsPingsEntity g
            where g.timestamp = (
                select max(g2.timestamp) from GpsPingsEntity g2 where g2.driverId = g.driverId
            )
            """)
    List<GpsPingsEntity> findLatestForEachDriver();

    @Query("""
            select g from GpsPingsEntity g
            where g.timestamp >= :since
              and g.timestamp = (
                select max(g2.timestamp) from GpsPingsEntity g2 where g2.driverId = g.driverId
              )
            order by g.driverId
            """)
    List<GpsPingsEntity> findLatestForEachDriverSince(@Param("since") LocalDateTime since);

    long deleteByTimestampBefore(LocalDateTime cutoff);
}
