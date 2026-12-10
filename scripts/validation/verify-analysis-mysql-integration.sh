#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
task_dir="$(mktemp -d)"
container="sidepick-analysis-ci-${GITHUB_RUN_ID:-local}-$$"
app_pid=""

cleanup() {
  if [[ -n "$app_pid" ]]; then
    kill "$app_pid" 2>/dev/null || true
    wait "$app_pid" 2>/dev/null || true
  fi
  docker rm -f "$container" >/dev/null 2>&1 || true
  git -C "$repo_root" worktree remove --force "$task_dir/pre-v4" >/dev/null 2>&1 || true
  rm -rf "$task_dir"
}
trap cleanup EXIT

git -C "$repo_root" worktree add --detach "$task_dir/pre-v4" 70358ba2f89708a9f010574102f95845f94ff778
mvn -B -ntp -q -f "$task_dir/pre-v4/server/pom.xml" -DskipTests package
mvn -B -ntp -q -f "$repo_root/server/pom.xml" -DskipTests package
base_jar="$task_dir/pre-v4/server/target/failforward-backend-0.0.1-SNAPSHOT.jar"
current_jar="$repo_root/server/target/failforward-backend-0.0.1-SNAPSHOT.jar"

docker run -d --name "$container" --publish 127.0.0.1::3306 \
  --env MYSQL_ROOT_PASSWORD=smoke --env MYSQL_DATABASE=sidepick_migration mysql:8.4.8 >/dev/null
for attempt in $(seq 1 60); do
  if docker exec "$container" mysql -uroot -psmoke sidepick_migration -N -e 'SELECT 1' >/dev/null 2>&1; then break; fi
  sleep 2
done
docker exec "$container" mysql -uroot -psmoke sidepick_migration -N -e 'SELECT 1' >/dev/null
mysql_port="$(docker port "$container" 3306/tcp | head -n1 | awk -F: '{print $NF}')"

export SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:${mysql_port}/sidepick_migration?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Seoul"
export SPRING_DATASOURCE_USERNAME=root SPRING_DATASOURCE_PASSWORD=smoke
export APP_JWT_SECRET=sidepick-migration-ci-only-secret-32-bytes
export APP_MAIL_ENABLED=false APP_EMAIL_VERIFICATION_EXPOSE_CODE=true
export AI_SERVER_URL=http://127.0.0.1:65530 AI_SERVER_CONNECT_TIMEOUT=200 AI_SERVER_READ_TIMEOUT=200
export SERVER_PORT=18081

start_app() {
  local jar="$1" log="$2"
  java -jar "$jar" >"$log" 2>&1 &
  app_pid=$!
  for attempt in $(seq 1 60); do
    if curl -fsS http://127.0.0.1:18081/api/health >/dev/null 2>&1; then return 0; fi
    if ! kill -0 "$app_pid" 2>/dev/null; then break; fi
    sleep 2
  done
  tail -n 100 "$log"
  return 1
}

stop_app() {
  kill "$app_pid" 2>/dev/null || true
  wait "$app_pid" 2>/dev/null || true
  app_pid=""
}

# PR #7 has the full application schema before analysis_requests existed.
export SPRING_FLYWAY_ENABLED=false SPRING_JPA_HIBERNATE_DDL_AUTO=create
start_app "$base_jar" "$task_dir/base.log"
stop_app
docker exec "$container" mysql -uroot -psmoke sidepick_migration -N -e \
  "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='sidepick_migration' AND table_name='failure_experiences'" | grep -qx 1

# Baseline the existing schema at V3, then run the real Flyway V4 and JPA validate.
export SPRING_FLYWAY_ENABLED=true SPRING_FLYWAY_BASELINE_VERSION=3 SPRING_JPA_HIBERNATE_DDL_AUTO=validate
start_app "$current_jar" "$task_dir/migrated.log"
docker exec "$container" mysql -uroot -psmoke sidepick_migration -N -e \
  "SELECT COUNT(*) FROM flyway_schema_history WHERE version='4' AND success=1" | grep -qx 1
python3 "$repo_root/scripts/validation/analysis_mysql_flow.py" create "$task_dir/flow.json"
experience_id="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$task_dir/flow.json")"
assert_request_state() {
  local expected="$1"
  docker exec "$container" mysql -uroot -psmoke sidepick_migration -N -e \
    "SELECT CONCAT(status,':',attempts) FROM analysis_requests WHERE experience_id=${experience_id}" | grep -qx "$expected"
}
assert_request_state ERROR:1
stop_app

start_app "$current_jar" "$task_dir/restarted.log"
python3 "$repo_root/scripts/validation/analysis_mysql_flow.py" check "$task_dir/flow.json"
assert_request_state ERROR:1
python3 "$repo_root/scripts/validation/analysis_mysql_flow.py" retry "$task_dir/flow.json"
assert_request_state ERROR:2
stop_app

docker exec "$container" mysql -uroot -psmoke sidepick_migration -N -e \
  "UPDATE analysis_requests SET status='PENDING', generation=generation+1, last_error_code=NULL WHERE experience_id=${experience_id}"
start_app "$current_jar" "$task_dir/pending-recovery.log"
python3 "$repo_root/scripts/validation/analysis_mysql_flow.py" recovered "$task_dir/flow.json"
assert_request_state ERROR:3
echo 'Flyway V4, JPA validation, ERROR persistence, owner retry, and PENDING restart recovery passed.'
