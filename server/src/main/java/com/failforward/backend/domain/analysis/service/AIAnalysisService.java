package com.failforward.backend.domain.analysis.service;

import com.failforward.backend.common.api.AiServerException;
import com.failforward.backend.common.api.AiServerParseException;
import com.failforward.backend.common.api.AiServerTimeoutException;
import com.failforward.backend.common.api.NotFoundException;
import com.failforward.backend.common.config.AiServerProperties;
import com.failforward.backend.common.security.CurrentUserProvider;
import com.failforward.backend.domain.analysis.dto.AiServerDtos.AiAnalysisRequest;
import com.failforward.backend.domain.analysis.dto.AiServerDtos.AiAnalysisResponse;
import com.failforward.backend.domain.analysis.dto.AnalysisDtos.MatchedCaseResponse;
import com.failforward.backend.domain.analysis.dto.AnalysisDtos.PatternAnalysisResponse;
import com.failforward.backend.domain.analysis.dto.AnalysisDtos.AnalysisReportResponse;
import com.failforward.backend.domain.analysis.entity.AiAnalysis;
import com.failforward.backend.domain.analysis.entity.AnalysisRequest;
import com.failforward.backend.domain.analysis.entity.MatchedCase;
import com.failforward.backend.domain.analysis.repository.AiAnalysisRepository;
import com.failforward.backend.domain.analysis.repository.AnalysisRequestRepository;
import com.failforward.backend.domain.analysis.repository.MatchedCaseRepository;
import com.failforward.backend.domain.experience.entity.FailureExperience;
import com.failforward.backend.domain.experience.repository.FailureExperienceRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.net.SocketTimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConversionException;
import org.springframework.stereotype.Service;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AIAnalysisService {

    private final FailureExperienceRepository experienceRepository;
    private final AiAnalysisRepository aiAnalysisRepository;
    private final AnalysisRequestRepository analysisRequestRepository;
    private final MatchedCaseRepository matchedCaseRepository;
    @Qualifier("aiRestTemplate")
    private final RestTemplate aiRestTemplate;
    private final AiServerProperties aiServerProperties;
    private final AIAnalysisSupport analysisSupport;
    private final DemoScenarioSupport demoScenarioSupport;
    private final CurrentUserProvider currentUserProvider;
    @Qualifier("analysisTaskExecutor")
    private final Executor analysisTaskExecutor;
    private final PlatformTransactionManager transactionManager;
    private final ApplicationEventPublisher eventPublisher;
    private final Set<Long> inFlightExperienceIds = ConcurrentHashMap.newKeySet();
    private final Set<Long> pendingRefreshIds = ConcurrentHashMap.newKeySet();

    public Optional<AiAnalysis> findByExperience(FailureExperience experience) {
        return aiAnalysisRepository.findByExperience(experience);
    }

    public PatternAnalysisResponse getAnalysis(Long experienceId) {
        FailureExperience experience = getExperience(experienceId);
        AiAnalysis analysis = aiAnalysisRepository.findByExperience(experience)
                .orElseThrow(() -> new NotFoundException("Analysis result not found."));
        return PatternAnalysisResponse.from(analysis);
    }

    public AnalysisReportResponse getReport(Long experienceId) {
        FailureExperience experience = getExperience(experienceId);
        AnalysisRequest.Status requestStatus = analysisRequestRepository.findById(experienceId)
                .map(AnalysisRequest::getStatus).orElse(null);
        if (requestStatus == AnalysisRequest.Status.ERROR) {
            return AnalysisReportResponse.error(experience);
        }
        if (requestStatus == AnalysisRequest.Status.PENDING) {
            return AnalysisReportResponse.notReady(experience);
        }
        Optional<AiAnalysis> analysis = aiAnalysisRepository.findByExperience(experience);
        if (analysis.isEmpty()) {
            return AnalysisReportResponse.notReady(experience);
        }

        List<MatchedCase> similarCases = matchedCaseRepository.findByAnalysis(analysis.get());
        return AnalysisReportResponse.from(experience, analysis.get(), similarCases);
    }

    @Transactional
    public PatternAnalysisResponse createAnalysis(Long experienceId) {
        FailureExperience experience = getExperience(experienceId);
        if (!experience.getUser().getId().equals(currentUserProvider.getCurrentUser().id())) {
            throw new AccessDeniedException("Only the experience owner can request analysis.");
        }
        Optional<AiAnalysis> existing = aiAnalysisRepository.findByExperience(experience);
        if (existing.isPresent()) {
            return PatternAnalysisResponse.from(existing.get());
        }
        AiAnalysis analysis = requestAndPersistAnalysis(experience);
        analysisRequestRepository.findById(experienceId).ifPresent(AnalysisRequest::ready);
        return PatternAnalysisResponse.from(analysis);
    }

    @Transactional
    public void retryAnalysis(Long experienceId) {
        FailureExperience experience = getExperience(experienceId);
        if (!experience.getUser().getId().equals(currentUserProvider.getCurrentUser().id())) {
            throw new AccessDeniedException("Only the experience owner can request analysis.");
        }
        requestAnalysisAfterCommit(experienceId, true);
    }

    public List<MatchedCaseResponse> getMatchedCases(Long analysisId) {
        AiAnalysis analysis = aiAnalysisRepository.findById(analysisId)
                .orElseThrow(() -> new NotFoundException("Analysis result not found."));
        return matchedCaseRepository.findByAnalysis(analysis).stream()
                .map(MatchedCaseResponse::from)
                .toList();
    }

    @Transactional
    public Optional<AiAnalysis> analyzeAfterExperienceCreate(FailureExperience experience) {
        Optional<AiAnalysis> existing = aiAnalysisRepository.findByExperience(experience);
        if (existing.isPresent()) {
            return existing;
        }
        Optional<AiAnalysis> demoAnalysis = persistDemoScenarioAnalysisIfMatched(experience, null);
        if (demoAnalysis.isPresent()) {
            return demoAnalysis;
        }
        requestAnalysisAfterCommit(experience.getId(), false);
        return Optional.empty();
    }

    @Transactional
    public Optional<AiAnalysis> reanalyzeAfterExperienceUpdate(FailureExperience experience) {
        Optional<AiAnalysis> existing = aiAnalysisRepository.findByExperience(experience);
        Optional<AiAnalysis> demoAnalysis = persistDemoScenarioAnalysisIfMatched(experience, existing.orElse(null));
        if (demoAnalysis.isPresent()) {
            return demoAnalysis;
        }
        requestAnalysisAfterCommit(experience.getId(), true);
        return existing;
    }

    private void requestAnalysisAfterCommit(Long experienceId, boolean forceRefresh) {
        AnalysisRequest request = analysisRequestRepository.findById(experienceId)
                .orElseGet(() -> AnalysisRequest.create(experienceId));
        long generation = request.requestAgain();
        analysisRequestRepository.save(request);
        eventPublisher.publishEvent(new AnalysisRequestedEvent(experienceId, forceRefresh, generation));
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(fixedDelayString = "${app.analysis.pending-scan-delay-ms:30000}")
    public void recoverPendingAnalysis() {
        analysisRequestRepository.findByStatus(AnalysisRequest.Status.PENDING)
                .forEach(request -> scheduleAnalysis(request.getExperienceId(), true, request.getGeneration()));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleAnalysisRequested(AnalysisRequestedEvent event) {
        scheduleAnalysis(event.experienceId(), event.forceRefresh(), event.generation());
    }

    private void scheduleAnalysis(Long experienceId, boolean forceRefresh, long generation) {
        if (!inFlightExperienceIds.add(experienceId)) {
            if (forceRefresh) {
                pendingRefreshIds.add(experienceId);
            }
            log.info("ai_analysis_request_already_in_flight experienceId={}", experienceId);
            return;
        }

        try {
            analysisTaskExecutor.execute(() -> {
                TransactionTemplate template = new TransactionTemplate(transactionManager);
                template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                try {
                    template.executeWithoutResult(status -> processAnalysisJob(experienceId, forceRefresh, generation));
                } catch (AiServerException exception) {
                    String errorCode = exception instanceof AiServerTimeoutException ? "ANALYSIS_TIMEOUT"
                            : exception instanceof AiServerParseException ? "AI_PARSE_ERROR" : "AI_UPSTREAM_ERROR";
                    markFailed(experienceId, generation, errorCode);
                    log.warn("AI analysis skipped for experienceId={} because AI server call failed: {}",
                            experienceId, exception.getMessage());
                } catch (ObjectOptimisticLockingFailureException exception) {
                    boolean superseded = analysisRequestRepository.findById(experienceId)
                            .map(request -> request.getGeneration() != generation).orElse(false);
                    if (superseded) {
                        log.info("AI analysis result superseded by a newer request for experienceId={}", experienceId);
                    } else {
                        markFailed(experienceId, generation, "ANALYSIS_FAILED");
                        log.error("AI analysis state update conflicted for experienceId={}", experienceId, exception);
                        throw exception;
                    }
                } catch (RuntimeException exception) {
                    markFailed(experienceId, generation,
                            exception instanceof org.springframework.dao.DataAccessException
                                    ? "DB_WRITE_FAILED" : "ANALYSIS_FAILED");
                    log.error("AI analysis persistence failed for experienceId={}", experienceId, exception);
                    throw exception;
                } finally {
                    inFlightExperienceIds.remove(experienceId);
                    if (pendingRefreshIds.remove(experienceId)) {
                        analysisRequestRepository.findById(experienceId)
                                .filter(request -> request.getStatus() == AnalysisRequest.Status.PENDING)
                                .ifPresent(request -> scheduleAnalysis(experienceId, true, request.getGeneration()));
                    }
                }
            });
        } catch (RuntimeException exception) {
            inFlightExperienceIds.remove(experienceId);
            log.error("Could not schedule AI analysis for experienceId={}; persisted PENDING row will be scanned again",
                    experienceId, exception);
        }
    }

    private void processAnalysisJob(Long experienceId, boolean forceRefresh, long generation) {
        AnalysisRequest request = analysisRequestRepository.findById(experienceId).orElseThrow();
        if (request.getGeneration() != generation) {
            return;
        }
        FailureExperience experience = getExperience(experienceId);
        AiAnalysis existingAnalysis = aiAnalysisRepository.findByExperience(experience).orElse(null);
        if (existingAnalysis != null && !forceRefresh) {
            request.ready();
            return;
        }
        requestAndPersistAnalysis(experience, existingAnalysis);
        request.ready();
    }

    private void markFailed(Long experienceId, long generation, String errorCode) {
        try {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            template.executeWithoutResult(status -> analysisRequestRepository.findById(experienceId)
                    .filter(request -> request.getGeneration() == generation)
                    .ifPresent(request -> request.error(errorCode)));
        } catch (RuntimeException exception) {
            log.error("Could not persist AI analysis failure for experienceId={}", experienceId, exception);
        }
    }

    private AiAnalysis requestAndPersistAnalysis(FailureExperience experience) {
        return requestAndPersistAnalysis(experience, null);
    }

    private AiAnalysis requestAndPersistAnalysis(FailureExperience experience, AiAnalysis existingAnalysis) {
        log.info("ai_analysis_request_started {}", analysisSupport.buildAiLogFields(experience.getId(), null, null, null));
        AiAnalysisResponse response = requestAnalysis(experience);
        String emptyRiskFactors = analysisSupport.writeJson(List.of());

        AiAnalysis analysis = existingAnalysis;
        if (analysis == null) {
            analysis = AiAnalysis.create(
                    experience,
                    analysisSupport.writeJson(response.keywords()),
                    analysisSupport.buildAdviceJson(experience, response),
                    response.summary(),
                    analysisSupport.truncate(response.failureCategory(), 50),
                    analysisSupport.normalizeRiskLevel(response.riskLevel()),
                    emptyRiskFactors,
                    analysisSupport.toRiskScore(response.riskLevel())
            );
        } else {
            analysis.updateFromAiResult(
                    analysisSupport.writeJson(response.keywords()),
                    analysisSupport.buildAdviceJson(experience, response),
                    response.summary(),
                    analysisSupport.truncate(response.failureCategory(), 50),
                    analysisSupport.normalizeRiskLevel(response.riskLevel()),
                    emptyRiskFactors,
                    analysisSupport.toRiskScore(response.riskLevel())
            );
            matchedCaseRepository.deleteByAnalysis(analysis);
        }
        analysis = aiAnalysisRepository.save(analysis);

        List<FailureExperience> similarExperiences = findSimilarExperiences(experience);
        List<MatchedCase> matchedCases = analysisSupport.createMatchedCasesFromExperiences(
                analysis,
                experience,
                similarExperiences,
                response
        );
        if (!matchedCases.isEmpty()) {
            matchedCaseRepository.saveAll(matchedCases);
        }

        log.info("ai_analysis_response_stored {}",
                analysisSupport.buildAiLogFields(experience.getId(), analysis.getId(), null, null));
        return analysis;
    }

    private List<FailureExperience> findSimilarExperiences(FailureExperience experience) {
        if (experience.getId() == null || experience.getCategory() == null || experience.getCategory().getId() == null) {
            return List.of();
        }

        PageRequest topThree = PageRequest.of(0, 3);
        List<FailureExperience> exactMatches = experienceRepository.findPublicSimilarByCategoryAndFailureReason(
                experience.getId(),
                experience.getCategory().getId(),
                experience.getFailureReason(),
                topThree
        );
        if (!exactMatches.isEmpty()) {
            return exactMatches;
        }

        return experienceRepository.findPublicSimilarByCategory(
                experience.getId(),
                experience.getCategory().getId(),
                topThree
        );
    }

    private Optional<AiAnalysis> persistDemoScenarioAnalysisIfMatched(
            FailureExperience experience,
            AiAnalysis existingAnalysis
    ) {
        Optional<DemoScenarioSupport.DemoScenario> scenario = demoScenarioSupport.match(experience);
        if (scenario.isEmpty()) {
            return Optional.empty();
        }

        experience.updateStructuredData(demoScenarioSupport.mergeStructuredData(experience, scenario.get()));
        FailureExperience savedExperience = experienceRepository.save(experience);

        AiAnalysis analysis = existingAnalysis;
        if (analysis == null) {
            analysis = AiAnalysis.create(
                    savedExperience,
                    analysisSupport.writeJson(scenario.get().keywords()),
                    analysisSupport.writeJson(scenario.get().advice()),
                    scenario.get().summary(),
                    analysisSupport.truncate(scenario.get().failureCategory(), 50),
                    analysisSupport.normalizeRiskLevel(scenario.get().riskLevel()),
                    analysisSupport.writeJson(scenario.get().riskFactors()),
                    scenario.get().riskScore()
            );
        } else {
            analysis.updateFromAiResult(
                    analysisSupport.writeJson(scenario.get().keywords()),
                    analysisSupport.writeJson(scenario.get().advice()),
                    scenario.get().summary(),
                    analysisSupport.truncate(scenario.get().failureCategory(), 50),
                    analysisSupport.normalizeRiskLevel(scenario.get().riskLevel()),
                    analysisSupport.writeJson(scenario.get().riskFactors()),
                    scenario.get().riskScore()
            );
            matchedCaseRepository.deleteByAnalysis(analysis);
        }

        analysis = aiAnalysisRepository.save(analysis);
        matchedCaseRepository.saveAll(buildDemoMatchedCases(analysis, scenario.get()));
        log.info("demo_scenario_analysis_stored experienceId={} scenario={}",
                savedExperience.getId(), scenario.get().code());
        return Optional.of(analysis);
    }

    private List<MatchedCase> buildDemoMatchedCases(
            AiAnalysis analysis,
            DemoScenarioSupport.DemoScenario scenario
    ) {
        List<MatchedCase> matchedCases = new ArrayList<>();
        for (int index = 0; index < scenario.similarCaseIds().size(); index++) {
            Long similarCaseId = scenario.similarCaseIds().get(index);
            FailureExperience similarExperience = experienceRepository.findWithUserAndCategoryById(similarCaseId)
                    .orElseThrow(() -> new NotFoundException("Demo similar case not found."));
            Optional<AiAnalysis> similarAnalysis = aiAnalysisRepository.findByExperience(similarExperience);

            String summary = similarAnalysis.map(AiAnalysis::getStructuredSummary)
                    .filter(value -> value != null && !value.isBlank())
                    .orElse(similarExperience.getContent());
            String keyLesson = similarExperience.getLessonsLearned() != null
                    && !similarExperience.getLessonsLearned().isBlank()
                    ? similarExperience.getLessonsLearned()
                    : similarExperience.getContent();

            matchedCases.add(MatchedCase.create(
                    analysis,
                    String.valueOf(similarCaseId),
                    similarExperience.getTitle(),
                    summary,
                    keyLesson,
                    scenario.matchRates().get(index)
            ));
        }
        return matchedCases;
    }

    private AiAnalysisResponse requestAnalysis(FailureExperience experience) {
        String endpoint = aiServerProperties.url() + "/analyze";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<AiAnalysisRequest> request = new HttpEntity<>(AiAnalysisRequest.from(experience), headers);

        try {
            AiAnalysisResponse response = aiRestTemplate.postForObject(endpoint, request, AiAnalysisResponse.class);
            if (response == null) {
                throw new AiServerException("AI server returned an empty response.");
            }
            log.info("ai_analysis_response_received {}", analysisSupport.buildAiLogFields(experience.getId(), null, null, null));
            return response;
        } catch (ResourceAccessException exception) {
            if (hasCause(exception, SocketTimeoutException.class)) {
                log.warn("ai_analysis_request_timeout {}", analysisSupport.buildAiLogFields(experience.getId(), null, null,
                        exception.getMessage()), exception);
                throw new AiServerTimeoutException("AI server timeout.", exception);
            }
            log.warn("ai_analysis_connection_failed {}", analysisSupport.buildAiLogFields(experience.getId(), null, null,
                    exception.getMessage()), exception);
            throw new AiServerException("AI server connection failed.", exception);
        } catch (RestClientException exception) {
            if (hasCause(exception, HttpMessageConversionException.class)) {
                log.error("ai_analysis_response_parse_failed {}", analysisSupport.buildAiLogFields(experience.getId(), null, null,
                        exception.getMessage()), exception);
                throw new AiServerParseException("AI response parsing failed.", exception);
            }
            log.warn("ai_analysis_request_failed {}", analysisSupport.buildAiLogFields(experience.getId(), null, null,
                    exception.getMessage()), exception);
            throw new AiServerException("AI server request failed.", exception);
        } catch (Exception exception) {
            log.error("ai_analysis_response_parse_failed {}", analysisSupport.buildAiLogFields(experience.getId(), null, null,
                    exception.getMessage()), exception);
            throw new AiServerParseException("AI response parsing failed.", exception);
        }
    }

    private boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private FailureExperience getExperience(Long experienceId) {
        return experienceRepository.findWithUserAndCategoryById(experienceId)
                .orElseThrow(() -> new NotFoundException("Experience not found."));
    }

}
