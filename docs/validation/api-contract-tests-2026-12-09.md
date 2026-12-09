# Backend API test contract alignment

Date: 2026-12-09 (Asia/Seoul). This draft branch starts from public `main` `ed040ead01ac62b4a036457a2446cd73a49932a2`. It updates test expectations only; runtime API status codes, payloads and category seed data are unchanged.

The clean public base ran **41 tests: 15 failures, 0 errors, 0 skipped** in an isolated H2 MySQL-mode `test` profile. Failed assertions expected an older envelope (`data.code`/`data.detail`), HTTP 400 for validation errors, and five default categories. Current code returns a top-level `errorCode`, HTTP 422 for validation failures and seeds eight categories. The expected codes are `AUTH_REQUIRED`, `FORBIDDEN`, `EXPERIENCE_NOT_FOUND` and `VALIDATION_ERROR` according to the current security/exception handlers.

After changing nine test files, the same complete suite ran **41 tests: 0 failures, 0 errors, 0 skipped**. Environment: Windows x64, `maven:3.9.9-eclipse-temurin-17` container, Java 17.0.15, H2 MySQL mode. Command: `mvn -f server/pom.xml test`. No real MySQL, FastAPI, production API, user DB or user data was used.

The adjacent analysis-isolation draft PR #7 uses a different checkout and still requires team review. This test-only PR does not prove its asynchronous behavior. After any merge, rerun the complete suite on the resulting PR head; do not combine results from different SHAs.
