package com.failforward.backend.domain.analysis.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Entity
@Table(name = "analysis_requests")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AnalysisRequest {

    public enum Status { PENDING, READY, ERROR }

    @Id
    @Column(name = "experience_id")
    private Long experienceId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    @Column(nullable = false)
    private long generation;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "last_error_code", length = 32)
    private String lastErrorCode;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Version
    @Column(name = "row_version", nullable = false)
    private Long rowVersion;

    public static AnalysisRequest create(Long experienceId) {
        AnalysisRequest request = new AnalysisRequest();
        request.experienceId = experienceId;
        request.status = Status.PENDING;
        request.updatedAt = LocalDateTime.now();
        return request;
    }

    public long requestAgain() {
        generation++;
        status = Status.PENDING;
        lastErrorCode = null;
        updatedAt = LocalDateTime.now();
        return generation;
    }

    public void ready() {
        status = Status.READY;
        attempts++;
        lastErrorCode = null;
        updatedAt = LocalDateTime.now();
    }

    public void error(String code) {
        status = Status.ERROR;
        attempts++;
        lastErrorCode = code;
        updatedAt = LocalDateTime.now();
    }
}
