package com.failforward.backend.domain.experience.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.failforward.backend.support.ApiIntegrationTestSupport;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({"test", "analysis-async"})
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:sidepick-ai-async;MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExperienceAsyncCommitIntegrationTest extends ApiIntegrationTestSupport {

    @Autowired private RestTemplate aiRestTemplate;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    void creationCommitsWhileAiWorkerIsStillWaiting() throws Exception {
        CountDownLatch aiCalled = new CountDownLatch(1);
        CountDownLatch releaseAi = new CountDownLatch(1);
        MockRestServiceServer mockServer = MockRestServiceServer.bindTo(aiRestTemplate).build();
        mockServer.expect(requestTo("http://localhost:8001/analyze"))
                .andExpect(method(POST))
                .andRespond(request -> {
                    aiCalled.countDown();
                    try {
                        if (!releaseAi.await(10, TimeUnit.SECONDS)) {
                            throw new IOException("Isolated AI response was not released");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Isolated AI response was interrupted", exception);
                    }
                    return withSuccess("{\"keywords\":[\"test\"],\"summary\":\"async result\",\"risk_level\":\"low\"}",
                            MediaType.APPLICATION_JSON).createResponse(request);
                });
        mockServer.expect(requestTo("http://localhost:8001/analyze"))
                .andExpect(method(POST))
                .andRespond(withSuccess("{\"keywords\":[\"updated\"],\"summary\":\"updated async result\",\"risk_level\":\"low\"}",
                        MediaType.APPLICATION_JSON));

        String token = registerAndLogin("async-commit@sidepick.dev", "password123", "asyncCommit", "20s");
        long experienceId;
        try {
            var result = mockMvc.perform(post("/api/experiences")
                            .header(HttpHeaders.AUTHORIZATION, bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"title\":\"Async commit\",\"content\":\"Experience commits before AI returns\",\"categoryId\":1,\"failureReason\":\"test\"}"))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.analysis").isEmpty())
                    .andReturn();
            experienceId = readId(result);

            assertThat(aiCalled.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from failure_experiences where id = ?", Integer.class, experienceId)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from ai_analysis where experience_id = ?", Integer.class, experienceId)).isZero();
            mockMvc.perform(get("/api/reports/{experienceId}", experienceId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.reportStatus").value("NOT_READY"));
            mockMvc.perform(patch("/api/experiences/{experienceId}", experienceId)
                            .header(HttpHeaders.AUTHORIZATION, bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"title\":\"Async commit updated\",\"content\":\"Updated while AI waits\",\"categoryId\":1,\"failureReason\":\"updated\"}"))
                    .andExpect(status().isOk());
        } finally {
            releaseAi.countDown();
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        String summary = "";
        while (System.nanoTime() < deadline && !"updated async result".equals(summary)) {
            var detail = mockMvc.perform(get("/api/experiences/{experienceId}", experienceId))
                    .andExpect(status().isOk()).andReturn();
            summary = objectMapper.readTree(detail.getResponse().getContentAsString())
                    .path("data").path("analysis").path("structuredSummary").asText();
            Thread.sleep(50);
        }
        assertThat(summary).isEqualTo("updated async result");
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from ai_analysis where experience_id = ?", Integer.class, experienceId)).isEqualTo(1);
        mockServer.verify();
    }
}
