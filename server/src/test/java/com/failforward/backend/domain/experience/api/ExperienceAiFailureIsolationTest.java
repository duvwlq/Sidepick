package com.failforward.backend.domain.experience.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.failforward.backend.domain.analysis.entity.AiAnalysis;
import com.failforward.backend.domain.analysis.entity.AnalysisRequest;
import com.failforward.backend.domain.analysis.repository.AiAnalysisRepository;
import com.failforward.backend.domain.analysis.repository.AnalysisRequestRepository;
import com.failforward.backend.domain.analysis.service.AIAnalysisService;
import com.failforward.backend.support.ApiIntegrationTestSupport;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:sidepick-ai-failure;MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExperienceAiFailureIsolationTest extends ApiIntegrationTestSupport {
    @Autowired private RestTemplate aiRestTemplate;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @SpyBean private AiAnalysisRepository aiAnalysisRepository;
    @Autowired private AnalysisRequestRepository analysisRequestRepository;
    @Autowired private AIAnalysisService aiAnalysisService;

    private MockRestServiceServer mockServer;

    @BeforeEach
    void setUp() {
        mockServer = MockRestServiceServer.bindTo(aiRestTemplate).build();
    }

    @Test void ai500() throws Exception {
        expect(withServerError());
        assertResult("http500", 201, 1, 0);
    }

    @Test void connectionFailure() throws Exception {
        expect(withException(new ConnectException("isolated connection failure")));
        assertResult("connect", 201, 1, 0);
    }

    @Test void timeout() throws Exception {
        expect(withException(new SocketTimeoutException("isolated timeout")));
        assertResult("timeout", 201, 1, 0);
    }

    @Test void malformedResponse() throws Exception {
        expect(withSuccess("{invalid-json", MediaType.APPLICATION_JSON));
        assertResult("malformed", 201, 1, 0);
    }

    @Test void analysisPersistenceFailure() throws Exception {
        expect(withSuccess("{\"keywords\":[\"test\"],\"summary\":\"test\",\"risk_level\":\"low\"}",
                MediaType.APPLICATION_JSON));
        doThrow(new DataIntegrityViolationException("isolated analysis insert failure"))
                .when(aiAnalysisRepository).save(any(AiAnalysis.class));
        assertResult("dbfail", 201, 1, 0);
    }

    @Test void ownerCanRetryAfterAiFailureButAnotherUserCannot() throws Exception {
        expect(withServerError());
        mockServer.expect(requestTo("http://localhost:8001/analyze"))
                .andExpect(method(POST))
                .andRespond(withSuccess("{\"keywords\":[\"retry\"],\"summary\":\"retry succeeded\",\"risk_level\":\"low\"}",
                        MediaType.APPLICATION_JSON));
        String ownerToken = registerAndLogin("retry-owner@sidepick.dev", "password123", "retryOwner", "20s");
        String otherToken = registerAndLogin("retry-other@sidepick.dev", "password123", "retryOther", "20s");
        var created = mockMvc.perform(post("/api/experiences")
                        .header(HttpHeaders.AUTHORIZATION, bearer(ownerToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Retry target\",\"content\":\"Manual retry after AI 500\",\"categoryId\":1,\"failureReason\":\"test\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.analysis").isEmpty())
                .andReturn();
        long experienceId = readId(created);

        mockMvc.perform(get("/api/reports/{experienceId}", experienceId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reportStatus").value("ERROR"));
        mockMvc.perform(post("/api/experiences/{experienceId}/analysis", experienceId)
                        .header(HttpHeaders.AUTHORIZATION, bearer(otherToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/experiences/{experienceId}/analysis", experienceId)
                        .header(HttpHeaders.AUTHORIZATION, bearer(ownerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.structuredSummary").value("retry succeeded"));
        mockMvc.perform(get("/api/reports/{experienceId}", experienceId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reportStatus").value("READY"));
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from ai_analysis where experience_id = ?", Integer.class, experienceId)).isEqualTo(1);
        mockServer.verify();
    }

    @Test void ownerCanQueueDurableRetryButAnotherUserCannot() throws Exception {
        expect(withServerError());
        expect(withSuccess("{\"keywords\":[\"retry\"],\"summary\":\"queued retry succeeded\",\"risk_level\":\"low\"}",
                MediaType.APPLICATION_JSON));
        String ownerToken = registerAndLogin("queued-owner@sidepick.dev", "password123", "queuedOwner", "20s");
        String otherToken = registerAndLogin("queued-other@sidepick.dev", "password123", "queuedOther", "20s");
        long id = readId(mockMvc.perform(post("/api/experiences")
                        .header(HttpHeaders.AUTHORIZATION, bearer(ownerToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Queued retry\",\"content\":\"Persisted retry state\",\"categoryId\":1,\"failureReason\":\"test\"}"))
                .andExpect(status().isCreated()).andReturn());
        assertThat(analysisRequestRepository.findById(id).orElseThrow().getStatus())
                .isEqualTo(AnalysisRequest.Status.ERROR);
        mockMvc.perform(post("/api/experiences/{id}/analysis/retry", id)
                        .header(HttpHeaders.AUTHORIZATION, bearer(otherToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/experiences/{id}/analysis/retry", id)
                        .header(HttpHeaders.AUTHORIZATION, bearer(ownerToken)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.reportStatus").value("NOT_READY"));
        mockMvc.perform(get("/api/reports/{id}", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reportStatus").value("READY"))
                .andExpect(jsonPath("$.data.summary").value("queued retry succeeded"));
        AnalysisRequest request = analysisRequestRepository.findById(id).orElseThrow();
        assertThat(request.getStatus()).isEqualTo(AnalysisRequest.Status.READY);
        assertThat(request.getAttempts()).isEqualTo(2);
        mockServer.verify();
    }

    @Test void startupScannerReplaysPersistedPendingRequest() throws Exception {
        expect(withServerError());
        expect(withSuccess("{\"keywords\":[\"recovered\"],\"summary\":\"recovered result\",\"risk_level\":\"low\"}",
                MediaType.APPLICATION_JSON));
        String token = registerAndLogin("recover-owner@sidepick.dev", "password123", "recoverOwner", "20s");
        long id = readId(mockMvc.perform(post("/api/experiences")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Recovery target\",\"content\":\"Pending row survives worker loss\",\"categoryId\":1,\"failureReason\":\"test\"}"))
                .andExpect(status().isCreated()).andReturn());
        TransactionTemplate independent = new TransactionTemplate(transactionManager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.executeWithoutResult(status -> analysisRequestRepository.findById(id)
                .orElseThrow().requestAgain());
        assertThat(analysisRequestRepository.findById(id).orElseThrow().getStatus())
                .isEqualTo(AnalysisRequest.Status.PENDING);
        aiAnalysisService.recoverPendingAnalysis();
        mockMvc.perform(get("/api/reports/{id}", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reportStatus").value("READY"))
                .andExpect(jsonPath("$.data.summary").value("recovered result"));
        mockServer.verify();
    }

    private void expect(org.springframework.test.web.client.ResponseCreator response) {
        mockServer.expect(requestTo("http://localhost:8001/analyze"))
                .andExpect(method(POST)).andRespond(response);
    }

    private void assertResult(String caseName, int expectedStatus, int experienceRows, int analysisRows) throws Exception {
        String token = registerAndLogin("failure-" + caseName + "@sidepick.dev", "password123", caseName, "20s");
        var result = mockMvc.perform(post("/api/experiences")
                .header(HttpHeaders.AUTHORIZATION, bearer(token))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Isolation " + caseName + "\",\"content\":\"Failure isolation " + caseName + " test\",\"categoryId\":1,\"failureReason\":\"test " + caseName + "\"}"))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(expectedStatus);
        mockServer.verify();

        TransactionTemplate independent = new TransactionTemplate(transactionManager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.executeWithoutResult(status -> {
            Integer experiences = jdbcTemplate.queryForObject(
                    "select count(*) from failure_experiences where title = ?", Integer.class, "Isolation " + caseName);
            Integer analyses = jdbcTemplate.queryForObject("select count(*) from ai_analysis a join failure_experiences e on a.experience_id = e.id where e.title = ?",
                    Integer.class, "Isolation " + caseName);
            assertThat(experiences).isEqualTo(experienceRows);
            assertThat(analyses).isEqualTo(analysisRows);
            String persistedStatus = jdbcTemplate.queryForObject(
                    "select r.status from analysis_requests r join failure_experiences e on r.experience_id = e.id where e.title = ?",
                    String.class, "Isolation " + caseName);
            String persistedCode = jdbcTemplate.queryForObject(
                    "select r.last_error_code from analysis_requests r join failure_experiences e on r.experience_id = e.id where e.title = ?",
                    String.class, "Isolation " + caseName);
            Integer attempts = jdbcTemplate.queryForObject(
                    "select r.attempts from analysis_requests r join failure_experiences e on r.experience_id = e.id where e.title = ?",
                    Integer.class, "Isolation " + caseName);
            assertThat(persistedStatus).isEqualTo("ERROR");
            assertThat(persistedCode).isEqualTo(switch (caseName) {
                case "timeout" -> "ANALYSIS_TIMEOUT";
                case "malformed" -> "AI_PARSE_ERROR";
                case "dbfail" -> "DB_WRITE_FAILED";
                default -> "AI_UPSTREAM_ERROR";
            });
            assertThat(attempts).isEqualTo(1);
        });
    }
}
