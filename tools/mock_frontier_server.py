#!/usr/bin/env python3
"""A stand-in for the provider's Messages API (POST /v1/messages), for testing NL2KIF's use of
Frontier model LLM, without an API key or network access. Its replies mean nothing.

Usage: python3 tools/mock_frontier_server.py [PORT]
  PORT 0 (the default) picks a free port; the first line printed is "listening on PORT".
  Then point NL2KIF at it: ANTHROPIC_BASE_URL=http://127.0.0.1:PORT (or -Dnl2kif.anthropic.url=...).

Each reply carries the rate limit headers of the API: anthropic-ratelimit-tokens-limit
(100000), -remaining and -reset (one minute from now), and the input and output token ones.
Environment variables:
  MOCK_FRONTIER_USED     the share of the token budget used, per request: "0.3,0.6,0.96" gives
                       0.3 for the first request, 0.6 for the second, then 0.96 (default 0.1);
                       1 or more answers 429 (rate limited) with retry-after
  MOCK_FRONTIER_REPLY    the reply's text (default "John walks to a store.")
  MOCK_FRONTIER_UNIFIED  1: send a subscription's unified headers (5-hour window) instead
  MOCK_FRONTIER_LOG      a file to which each request's JSON body is appended, one per line
  MOCK_FRONTIER_ERROR    credit: answer every request 400, as for an account with no credits;
                       key: answer 401, as for a key that is not valid
A request without an x-api-key header is answered 401."""
import json, os, sys, time
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, HTTPServer

USED = [float(x) for x in os.environ.get("MOCK_FRONTIER_USED", "0.1").split(",") if x.strip()]
REPLY = os.environ.get("MOCK_FRONTIER_REPLY", "John walks to a store.")
UNIFIED = os.environ.get("MOCK_FRONTIER_UNIFIED") == "1"
LOG = os.environ.get("MOCK_FRONTIER_LOG")
ERROR = os.environ.get("MOCK_FRONTIER_ERROR", "")
LIMIT = 100000
count = 0


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):          # quiet
        pass

    def send_json(self, status, body, used):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(data)))
        reset = datetime.now(timezone.utc) + timedelta(minutes=1)
        if UNIFIED:
            self.send_header("anthropic-ratelimit-unified-status", "allowed" if used < 1 else "rejected")
            self.send_header("anthropic-ratelimit-unified-5h-utilization", str(used))
            self.send_header("anthropic-ratelimit-unified-5h-reset", str(int(reset.timestamp())))
            self.send_header("anthropic-ratelimit-unified-7d-utilization", "0.01")
            self.send_header("anthropic-ratelimit-unified-7d-reset", str(int(reset.timestamp()) + 86400))
            self.send_header("anthropic-ratelimit-unified-representative-claim", "five_hour")
        else:
            remaining = max(0, int(LIMIT * (1 - used)))
            for kind in ("tokens", "input-tokens", "output-tokens"):
                self.send_header(f"anthropic-ratelimit-{kind}-limit", str(LIMIT))
                self.send_header(f"anthropic-ratelimit-{kind}-remaining", str(remaining if kind == "tokens" else LIMIT))
                self.send_header(f"anthropic-ratelimit-{kind}-reset", reset.strftime("%Y-%m-%dT%H:%M:%SZ"))
        if status == 429:
            self.send_header("retry-after", "60")
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        global count
        body = self.rfile.read(int(self.headers.get("content-length", 0))).decode("utf-8", "replace")
        if LOG:
            with open(LOG, "a") as log:
                log.write(body.replace("\n", " ") + "\n")
        used = USED[min(count, len(USED) - 1)] if USED else 0.1
        count += 1
        if self.path != "/v1/messages":
            return self.send_json(404, {"type": "error", "error": {"type": "not_found_error", "message": self.path}}, used)
        if not self.headers.get("x-api-key"):
            return self.send_json(401, {"type": "error", "error": {"type": "authentication_error", "message": "no x-api-key"}}, used)
        if ERROR == "credit":
            return self.send_json(400, {"type": "error", "error": {"type": "invalid_request_error", "message":
                "Your credit balance is too low to access the Anthropic API. Please go to Plans & Billing to upgrade or purchase credits."}}, used)
        if ERROR == "key":
            return self.send_json(401, {"type": "error", "error": {"type": "authentication_error", "message": "invalid x-api-key"}}, used)
        if used >= 1:
            return self.send_json(429, {"type": "error", "error": {"type": "rate_limit_error", "message": "rate limited"}}, used)
        request = json.loads(body)
        text = REPLY if request.get("max_tokens", 1024) > 8 else "OK"
        self.send_json(200, {"id": "msg_mock", "type": "message", "role": "assistant", "model": request.get("model"),
                             "content": [{"type": "text", "text": text}], "stop_reason": "end_turn",
                             "usage": {"input_tokens": len(body) // 4, "output_tokens": len(text) // 4}}, used)


port = int(sys.argv[1]) if len(sys.argv) > 1 else 0
server = HTTPServer(("127.0.0.1", port), Handler)
print(f"listening on {server.server_address[1]}", flush=True)
server.serve_forever()
