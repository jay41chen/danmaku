#!/usr/bin/env bash
# seed-e2e.sh：幫本機 E2E 測試灌資料（可重複執行，第二次不會多建任何東西）
#
# 為什麼有這支：
#   Go 的 integration test 每個 pgstore test 開始前都會清空 danmaku_test 的 users / rooms
#   （server/internal/pgstore/db_test.go），所以 E2E 用的帳號和房間是「用完即丟」的，
#   需要的時候用這支重新建。
#
# 會建什麼（全部走 HTTP API，不寫 SQL）：
#   - 帳號 androidqa、e2euser01 ~ e2euser23，密碼都是 $SEED_PASSWORD
#   - e2euserNN 各自擁有 3 間房：「E2E NN-1」「E2E NN-2」「E2E NN-3」（server 上限每人 3 間）
#   - androidqa 不建房間
#
# 怎麼跑：
#   1. 啟動 server，連 danmaku_test（DATABASE_URL / REDIS_URL 指到測試用的 DB 與 Redis db 15），
#      並且設 CLIENT_IP_HEADER=X-Real-IP：
#        cd server && CLIENT_IP_HEADER=X-Real-IP go run ./cmd/server
#   2. SEED_PASSWORD=... scripts/seed-e2e.sh
#   可選：SEED_BASE_URL（預設 http://localhost:8080，只允許 localhost / 127.0.0.1）
#
# 限流與 X-Real-IP：
#   註冊限流是每個 client IP 每小時 5 次（RegisterIPRule），要建 24 個帳號。
#   server 在 CLIENT_IP_HEADER 有設時，限流的 IP 取自該 header 的值（必須是合法的單一 IP，
#   否則退回 RemoteAddr）。這支腳本每個帳號送不同的 X-Real-IP: 10.77.<序號>.1，讓每個帳號
#   各算一個 IP。
#   ！這只在「本機、且用 CLIENT_IP_HEADER=X-Real-IP 啟動」的 server 有效。
#   production 的 proxy（nginx / Railway edge）會覆蓋 X-Real-IP，client 偽造不了，
#   所以這招對 prod 無效，這支腳本也拒絕對非 localhost 執行。
#   遇到 429 會依 Retry-After 等待（上限 MAX_WAIT 秒），超過就報錯結束。
#   （server 沒設 CLIENT_IP_HEADER 時所有請求共用一個 IP，註冊到第 6 個就會被擋。）
set -euo pipefail

if ! command -v jq >/dev/null 2>&1; then
  echo "error: jq not found; install jq first (this script will not install it)" >&2
  exit 1
fi
if [ -z "${SEED_PASSWORD:-}" ]; then
  echo "error: SEED_PASSWORD is required (no default; the repo is public)" >&2
  exit 1
fi

BASE_URL="${SEED_BASE_URL:-http://localhost:8080}"
BASE_URL="${BASE_URL%/}"
host_port="${BASE_URL#*://}"
host_port="${host_port%%/*}"
host="${host_port%%:*}"
if [ "$host" != "localhost" ] && [ "$host" != "127.0.0.1" ]; then
  echo "error: refusing to run against host '$host'; only localhost / 127.0.0.1 are allowed" >&2
  exit 1
fi

MAX_WAIT=120 # 單次 429 願意等的秒數上限
ROOMS_PER_USER=3

tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT
body_file="$tmp_dir/body"
hdr_file="$tmp_dir/resp_headers"
auth_file="$tmp_dir/auth_header"
chmod 700 "$tmp_dir"

# 呼叫 API；結果：HTTP status 放 STATUS，body 在 $body_file
# 用法：call METHOD PATH IP [TOKEN] [JSON_BODY]
# token 與 body 不放在 argv（避免出現在 ps）：token 寫進 0700 暫存目錄的 header 檔，body 走 stdin
STATUS=""
call() {
  local method="$1" path="$2" ip="$3" token="${4:-}" json="${5:-}"
  local attempt=0 wait_s
  while :; do
    local -a args=(-sS -o "$body_file" -D "$hdr_file" -w '%{http_code}'
      -X "$method" -H "X-Real-IP: $ip" "$BASE_URL$path")
    if [ -n "$token" ]; then
      printf 'Authorization: Bearer %s\n' "$token" >"$auth_file"
      args+=(-H "@$auth_file")
    fi
    if [ -n "$json" ]; then
      args+=(-H 'Content-Type: application/json' --data-binary @-)
      STATUS="$(printf '%s' "$json" | curl "${args[@]}")"
    else
      STATUS="$(curl "${args[@]}" </dev/null)"
    fi
    rm -f "$auth_file"
    if [ "$STATUS" != "429" ]; then
      return 0
    fi
    attempt=$((attempt + 1))
    wait_s="$(grep -i '^retry-after:' "$hdr_file" | tr -d '\r' | awk '{print $2}' | head -n1 || true)"
    case "$wait_s" in '' | *[!0-9]*) wait_s=60 ;; esac
    if [ "$wait_s" -gt "$MAX_WAIT" ] || [ "$attempt" -gt 3 ]; then
      echo "error: rate limited (429) on $method $path; Retry-After=${wait_s}s exceeds limit or too many retries." >&2
      echo "       Is the server running with CLIENT_IP_HEADER=X-Real-IP? Otherwise wait and rerun." >&2
      exit 1
    fi
    echo "  rate limited on $method $path, waiting ${wait_s}s" >&2
    sleep "$((wait_s + 1))"
  done
}

error_code() { jq -r '.error.code // empty' "$body_file" 2>/dev/null || true; }

# login 成功回傳 0 並設 TOKEN；帳號不存在 / 密碼錯回傳 1
TOKEN=""
try_login() {
  local ip="$1" user="$2" payload
  payload="$(jq -n --arg u "$user" --arg p "$SEED_PASSWORD" '{username:$u,password:$p}')"
  call POST /login "$ip" "" "$payload"
  case "$STATUS" in
    200)
      TOKEN="$(jq -r '.access_token' "$body_file")"
      return 0
      ;;
    400)
      if [ "$(error_code)" = "invalid_credentials" ]; then return 1; fi
      ;;
  esac
  echo "error: login for $user failed: HTTP $STATUS code=$(error_code)" >&2
  exit 1
}

seed_user() {
  local idx="$1" user="$2" nrooms="$3"
  local ip="10.77.$idx.1" account_state="existing" payload created=0 n name

  if ! try_login "$ip" "$user"; then
    payload="$(jq -n --arg u "$user" --arg p "$SEED_PASSWORD" '{username:$u,password:$p}')"
    call POST /register "$ip" "" "$payload"
    case "$STATUS" in
      201) account_state="created" ;;
      409)
        echo "error: $user exists but SEED_PASSWORD does not match" >&2
        exit 1
        ;;
      *)
        echo "error: register $user failed: HTTP $STATUS code=$(error_code)" >&2
        exit 1
        ;;
    esac
    if ! try_login "$ip" "$user"; then
      echo "error: login right after register failed for $user" >&2
      exit 1
    fi
  fi

  if [ "$nrooms" -gt 0 ]; then
    call GET "/me/rooms?limit=50" "$ip" "$TOKEN"
    if [ "$STATUS" != "200" ]; then
      echo "error: GET /me/rooms for $user failed: HTTP $STATUS" >&2
      exit 1
    fi
    local existing
    existing="$(jq -r '.rooms[].room_name' "$body_file")"
    for n in $(seq 1 "$nrooms"); do
      name="$(printf 'E2E %s-%d' "${user#e2euser}" "$n")"
      if printf '%s\n' "$existing" | grep -Fxq -- "$name"; then continue; fi
      payload="$(jq -n --arg r "$name" '{room_name:$r}')"
      call POST /rooms "$ip" "$TOKEN" "$payload"
      if [ "$STATUS" != "201" ]; then
        echo "error: create room '$name' failed: HTTP $STATUS code=$(error_code)" >&2
        exit 1
      fi
      created=$((created + 1))
    done
  fi
  TOKEN="" # 用完即丟，不留在變數裡
  printf '%-10s %-8s rooms created: %d\n' "$user" "$account_state" "$created"
}

seed_user 0 androidqa 0
for i in $(seq 1 23); do
  seed_user "$i" "$(printf 'e2euser%02d' "$i")" "$ROOMS_PER_USER"
done
echo "done"
