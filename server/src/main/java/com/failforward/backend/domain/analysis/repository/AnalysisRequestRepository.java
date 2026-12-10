package com.failforward.backend.domain.analysis.repository;

import com.failforward.backend.domain.analysis.entity.AnalysisRequest;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AnalysisRequestRepository extends JpaRepository<AnalysisRequest, Long> {
    List<AnalysisRequest> findByStatus(AnalysisRequest.Status status);
}
