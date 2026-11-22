package com.hkt.devicehub.domain.repository;

import com.hkt.devicehub.domain.model.DeviceProject;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.model.RegistrationStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface RegisteredDeviceRepository extends JpaRepository<RegisteredDevice, Long> {

    Optional<RegisteredDevice> findByProjectAndDevEui(DeviceProject project, String devEui);

    List<RegisteredDevice> findByDevEui(String devEui);

    List<RegisteredDevice> findByProject(DeviceProject project);

    List<RegisteredDevice> findByStatus(RegistrationStatus status);

    long countByStatus(RegistrationStatus status);

    @Query("SELECT d FROM RegisteredDevice d "
            + "WHERE (:project IS NULL OR d.project = :project) "
            + "AND (:status IS NULL OR d.status = :status) "
            + "AND (:q IS NULL OR lower(d.devEui) LIKE %:q% "
            + "OR lower(d.externalRef) LIKE %:q% OR lower(d.deviceType) LIKE %:q%)")
    Page<RegisteredDevice> search(@Param("project") DeviceProject project,
                                  @Param("status") RegistrationStatus status,
                                  @Param("q") String q,
                                  Pageable pageable);

    /**
     * MR-4 review B2: the expected-report-interval write-back must be a
     * column-level UPDATE. The whole-entity read-modify-save previously used
     * here was overwritten by {@code TbRestBackfillChannel}'s round-start
     * stale-entity saves (the 2026-11-02 stuck-cursor incident mechanism) —
     * REST backfill delivers the ACK frame before WS, the write-back lands,
     * then the backfill round-end save rewrites the column with the stale
     * value. A column UPDATE cannot collide with other columns. Returns 1
     * when written, 0 when the device row is gone.
     */
    @Transactional
    @Modifying
    @Query("UPDATE RegisteredDevice d SET d.expectedReportIntervalSeconds = :seconds WHERE d.id = :id")
    int updateExpectedReportIntervalSeconds(@Param("id") Long id, @Param("seconds") int seconds);
}
