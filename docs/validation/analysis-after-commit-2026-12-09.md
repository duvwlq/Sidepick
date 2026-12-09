# Experience creation and AI analysis boundary

Date: 2026-12-09 (Asia/Seoul). This record is for the Sidepick draft analysis-isolation PR based on public `main` `ed040ead01ac62b4a036457a2446cd73a49932a2`. It does not describe the older public main as already isolated. Final PR HEAD, CI status and team review must be checked separately.

## Implemented contract

1. `ExperienceService.create` saves the experience in its own Spring transaction and returns `201` with no analysis in that creation response for ordinary experiences. Demo scenario analysis remains synchronous and is identified separately.
2. `AIAnalysisService` publishes an event in the creation/update transaction. An `AFTER_COMMIT` listener schedules analysis. A bounded thread pool on normal profiles runs AI HTTP, response conversion and analysis persistence inside a new transaction. Test profile uses a synchronous executor for deterministic failure-state assertions; a separate `test,analysis-async` profile exercises the real pool.
3. AI HTTP/parse exceptions are logged as AI failures. Other runtime exceptions, including DB persistence failures, are logged at error level and rethrown in the worker. Neither category rolls back an experience that has already committed. A DB failure in an asynchronous task is not reported to the caller as a failed creation.
4. `GET /api/reports/{experienceId}` returns `NOT_READY` while no analysis row exists and `READY` once one is stored. `NOT_READY` currently covers both pending and failed analysis; there is no durable job/error row, automatic retry, or outbox. The authenticated owner may manually retry with `POST /api/experiences/{experienceId}/analysis`; another authenticated user receives `403`. An update arriving while a worker is in flight queues one in-memory refresh; a process restart loses it. In-flight worker and manual retry concurrency remains a separate review risk.

```text
POST /api/experiences → experience INSERT → COMMIT → 201 with analysis empty
                                              ↓ AFTER_COMMIT event
                           bounded executor → REQUIRES_NEW transaction
                           AI HTTP → response conversion → analysis INSERT
                                              ↓
                               COMMIT or analysis-only rollback
```

## Validation and boundary

- Isolated checkout on Windows x64, Maven container `maven:3.9.9-eclipse-temurin-17`, Java 17.0.15, H2 `test` profile, `MockRestServiceServer`, no real FastAPI, MySQL, user data, or production credentials.
- `ExperienceAiFailureIsolationTest`: six tests pass, including AI 500, connection failure, timeout, malformed JSON, mocked analysis `DataIntegrityViolationException`, and owner-only manual retry. After each failure request, independent `REQUIRES_NEW` reads show one experience and zero analysis rows. Retry reaches `READY` and one analysis row.
- `ExperienceAiIntegrationTest`: three tests pass. The creation response is pending while later detail reads see stored analysis in the synchronous test profile; update response may contain the previous analysis while the new result is persisted after commit.
- `AnalysisApiIntegrationTest`: four tests pass. A pre-existing nested JSON list parsing defect surfaced when tests no longer had an outer rollback transaction; the parser now handles an escaped JSON string before falling back to legacy comma-separated values.
- `ExperienceAsyncCommitIntegrationTest`: one test passes with the real thread pool and a blocked mock AI response. The API returns `201` and an independently visible experience row while analysis is absent; an update arriving during the blocked worker triggers a queued refresh, and the final analysis has the updated summary.
- Focused result on the final local source: **14/14, failures 0, errors 0, skipped 0**. The complete backend suite on clean public `main` has **41 tests, 15 failures, 0 errors/skips**. This branch with isolated H2 databases, before the small in-flight refresh queue change, had **48 tests, the same 15 failures, 0 errors/skips**. Those failures are unrelated expected HTTP status/body/category assertions already present on public `main`; the PR CI runs the focused analysis tests and does not claim the whole suite is green. Exact-head CI must be checked after PR creation. Existing local Sidepick worktree and unrelated S3, frontend, performance, and deployment files were not copied into this isolated branch.

Do not claim that the first `201` exposes a future analysis DB failure, that failed analysis is durably queued for replay, that the old public SHA has this boundary, or that the local performance numbers and historical AWS operating period have been verified by this PR.
