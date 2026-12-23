package com.trilong.kpibackend.modules.training.repository;

import com.trilong.kpibackend.modules.training.entity.BaoCaoThamGiaDaoTao;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface BaoCaoThamGiaDaoTaoRepository extends JpaRepository<BaoCaoThamGiaDaoTao, Long> {

    Optional<BaoCaoThamGiaDaoTao> findBySessionIdAndUserId(Long sessionId, Long userId);

    List<BaoCaoThamGiaDaoTao> findByUserIdOrderByCreatedAtDesc(Long userId);

    List<BaoCaoThamGiaDaoTao> findByStatusOrderByCreatedAtDesc(String status);

    List<BaoCaoThamGiaDaoTao> findAllByOrderByCreatedAtDesc();

    long countByStatus(String status);
}
