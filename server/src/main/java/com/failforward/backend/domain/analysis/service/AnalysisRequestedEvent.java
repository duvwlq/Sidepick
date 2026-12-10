package com.failforward.backend.domain.analysis.service;

record AnalysisRequestedEvent(Long experienceId, boolean forceRefresh, long generation) {
}
