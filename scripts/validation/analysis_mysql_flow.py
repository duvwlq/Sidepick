"""Synthetic HTTP flow for the disposable MySQL migration CI job."""

import json
import sys
import time
from pathlib import Path
from urllib.request import Request, urlopen


BASE = "http://127.0.0.1:18081"
mode, state_path = sys.argv[1], Path(sys.argv[2])


def call(method, path, payload=None, token=None, expected=200):
    headers = {"Accept": "application/json"}
    if payload is not None:
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    request = Request(
        BASE + path,
        data=None if payload is None else json.dumps(payload).encode(),
        method=method,
        headers=headers,
    )
    with urlopen(request, timeout=8) as response:
        assert response.status == expected, (path, response.status)
        return json.load(response)


def wait_error(experience_id):
    for _ in range(60):
        report = call("GET", f"/api/reports/{experience_id}")["data"]
        if report["reportStatus"] == "ERROR":
            return
        time.sleep(0.5)
    raise AssertionError("analysis request did not reach ERROR")


if mode == "create":
    email = "migration-only@sidepick.invalid"
    code = call("POST", "/api/auth/email-verifications", {"email": email})["data"]["verificationCode"]
    assert len(code) == 6
    call("POST", "/api/auth/email-verifications/confirm", {"email": email, "code": code})
    call("POST", "/api/auth/register", {
        "email": email, "password": "synthetic-password-123", "nickname": "migrationOnly", "ageGroup": "20s"
    }, expected=201)
    token = call("POST", "/api/auth/login", {
        "email": email, "password": "synthetic-password-123"
    })["data"]["accessToken"]
    created = call("POST", "/api/experiences", {
        "title": "Migration-only experience", "content": "Synthetic failure analysis state",
        "categoryId": 1, "failureReason": "Synthetic test"
    }, token=token, expected=201)
    experience_id = created["data"]["id"]
    wait_error(experience_id)
    state_path.write_text(json.dumps({"id": experience_id, "token": token}))
elif mode in {"check", "retry", "recovered"}:
    state = json.loads(state_path.read_text())
    experience_id = state["id"]
    if mode == "check":
        report = call("GET", f"/api/reports/{experience_id}")["data"]
        assert report["reportStatus"] == "ERROR", report
    elif mode == "retry":
        response = call("POST", f"/api/experiences/{experience_id}/analysis/retry", token=state["token"], expected=202)
        assert response["data"]["reportStatus"] == "NOT_READY", response
        wait_error(experience_id)
    else:
        wait_error(experience_id)
else:
    raise SystemExit(f"unsupported mode: {mode}")

print(f"{mode}: PASS")
