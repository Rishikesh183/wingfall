"""OpenAI-compatible adapter for Claude Code and Codex on this laptop.

Runs Claude Code headless with your own Claude subscription, on your own machine, with all
tools disabled: the phone sends screen text, Claude returns one JSON action.

    python laptop/claude_adapter.py            # listens on 127.0.0.1:8787
    tailscale serve --bg 8787                  # HTTPS on your tailnet only (never Funnel)

Endpoints (bearer token required):
    GET  /v1/models             installed Claude models and/or codex (text only)
    POST /v1/chat/completions   one JSON reply (Wingfall accepts it for streamed requests too)
    GET  /v1/limits             Claude 5-hour and weekly usage, from Claude Code's rate-limit events

Speed: starting Claude Code costs about two seconds, so one process per model is started
ahead of time and waits for the next request.
"""

import base64
import hmac
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HOST, PORT = "127.0.0.1", int(os.environ.get("ADAPTER_PORT", "8787"))
HERE = Path(__file__).resolve().parent
TOKEN_FILE = HERE / ".env"
CLAUDE_MODELS = {"claude-code": "sonnet", "claude-code-haiku": "haiku", "claude-code-opus": "opus"}
REQUEST_TIMEOUT_S = 110  # under the phone's 120-second agent budget
MAX_BODY = 8 * 1024 * 1024
SYSTEM = ("You plan actions for a phone agent. The user message holds the agent's full instructions "
          "and the current request. Follow those instructions exactly and reply with only what they ask for.")
# Claude Code reads no project files: it runs in an empty folder with no settings, MCP servers or tools.
WORKDIR = Path(tempfile.gettempdir()) / "claude-adapter"
# Timing only: when a request arrived, how it ended and how long it took. Never prompts or replies.
REQUEST_LOG = HERE / "adapter-requests.log"
LOG_LOCK = threading.Lock()


def log_request(event: str) -> None:
    line = f"{time.strftime('%Y-%m-%d %H:%M:%S')} {event}\n"
    with LOG_LOCK:
        try:
            with REQUEST_LOG.open("a", encoding="utf-8") as log:
                log.write(line)
        except OSError:
            pass


def load_token() -> str:
    if TOKEN_FILE.exists():
        for line in TOKEN_FILE.read_text().splitlines():
            if line.startswith("ADAPTER_TOKEN="):
                token = line.split("=", 1)[1].strip()
                if token:
                    return token
        sys.exit("Set a non-empty ADAPTER_TOKEN in laptop/.env.")
    token = secrets.token_urlsafe(24)
    TOKEN_FILE.write_text(f"ADAPTER_TOKEN={token}\n")
    print(f"Created {TOKEN_FILE}. Enter its ADAPTER_TOKEN as the key on the phone.", flush=True)
    return token


TOKEN = ""


def executable(name: str) -> str | None:
    # Prefer the actual binary on Windows so cancellation also stops the worker, not just cmd.exe.
    path = shutil.which(name)
    if not path or not path.lower().endswith(".cmd"):
        return path
    root = Path(path).parent / "node_modules"
    if name == "claude":
        native = root / "@anthropic-ai/claude-code/bin/claude.exe"
        if native.is_file():
            return str(native)
    else:
        native = list(root.glob("@openai/codex/node_modules/@openai/codex-win32-*/vendor/*/bin/codex.exe"))
        if len(native) == 1:
            return str(native[0])
    return shutil.which(name + ".exe") or path


CLAUDE = executable("claude")
CODEX = executable("codex")
MODELS = dict.fromkeys(CLAUDE_MODELS, "claude-code") if CLAUDE else {}
if CODEX:
    MODELS["codex"] = "codex"


class Limits:
    lock = threading.Lock()
    five_hour = weekly = None  # 0..100
    five_resets = week_resets = None
    updated = 0.0

    @classmethod
    def update(cls, info: dict) -> None:
        windows = info.get("unifiedWindows") or {}
        with cls.lock:
            five, week = windows.get("five_hour"), windows.get("seven_day")
            if five and five.get("utilization") is not None:
                cls.five_hour, cls.five_resets = round(five["utilization"] * 100), five.get("resetsAt")
            if week and week.get("utilization") is not None:
                cls.weekly, cls.week_resets = round(week["utilization"] * 100), week.get("resetsAt")
            cls.updated = time.time()

    @classmethod
    def snapshot(cls) -> dict:
        with cls.lock:
            out = {"updated_at": int(cls.updated) or None}
            if cls.five_hour is not None:
                out.update(five_hour_pct=cls.five_hour, five_hour_resets_at=cls.five_resets)
            if cls.weekly is not None:
                out.update(weekly_pct=cls.weekly, weekly_resets_at=cls.week_resets)
            return out


class Warm:
    """One idle Claude Code process per model, started before it is needed."""

    lock = threading.Lock()
    ready: dict[str, subprocess.Popen] = {}

    @staticmethod
    def spawn(alias: str) -> subprocess.Popen:
        WORKDIR.mkdir(exist_ok=True)
        return subprocess.Popen(
            [CLAUDE, "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose",
                      *(["--effort", "low"] if alias == "sonnet" else []),
                      "--model", alias, "--tools", "", "--strict-mcp-config", "--setting-sources", "",
                      "--no-session-persistence", "--system-prompt", SYSTEM],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, cwd=WORKDIR,
            text=True, encoding="utf-8", bufsize=1)

    @classmethod
    def take(cls, alias: str) -> subprocess.Popen:
        with cls.lock:
            proc = cls.ready.pop(alias, None)
        if proc is None or proc.poll() is not None:
            proc = cls.spawn(alias)
        threading.Thread(target=cls.refill, args=(alias,), daemon=True).start()
        return proc

    @classmethod
    def refill(cls, alias: str) -> None:
        proc = cls.spawn(alias)
        with cls.lock:
            old = cls.ready.get(alias)
            cls.ready[alias] = proc
        if old and old.poll() is None:
            old.kill()


DATA_URI = re.compile(r"^data:(image/(?:jpeg|png|webp|gif));base64,(.+)$", re.S)


def to_claude_content(messages: list) -> list:
    """Flatten OpenAI chat messages into one Claude user turn (text plus images)."""
    blocks, text = [], []
    for message in messages:
        role, content = message.get("role", "user"), message.get("content")
        parts = content if isinstance(content, list) else [{"type": "text", "text": content or ""}]
        for part in parts:
            if part.get("type") == "text":
                text.append(f"[{role}]\n{part.get('text', '')}")
            elif part.get("type") == "image_url":
                match = DATA_URI.match((part.get("image_url") or {}).get("url", ""))
                if match:
                    base64.b64decode(match.group(2), validate=True)  # reject malformed images early
                    blocks.append({"type": "image", "source": {"type": "base64", "media_type": match.group(1),
                                                               "data": match.group(2)}})
    return [{"type": "text", "text": "\n\n".join(text)}] + blocks


def run_claude(model_id: str, messages: list) -> dict:
    alias = CLAUDE_MODELS[model_id]
    turn = {"type": "user", "message": {"role": "user", "content": to_claude_content(messages)}}
    proc = Warm.take(alias)
    timer = threading.Timer(REQUEST_TIMEOUT_S, proc.kill)
    timer.start()
    started = time.time()
    try:
        proc.stdin.write(json.dumps(turn) + "\n")
        proc.stdin.close()
        result = None
        for line in proc.stdout:
            try:
                event = json.loads(line)
            except ValueError:
                continue
            if event.get("type") == "rate_limit_event":
                Limits.update(event.get("rate_limit_info") or {})
            elif event.get("type") == "result":
                result = event
                break
    finally:
        timer.cancel()
        if proc.poll() is None:
            proc.kill()
    if result is None:
        raise TimeoutError("Claude Code ended without a result")
    if result.get("is_error"):
        raise RuntimeError(str(result.get("result") or result.get("subtype")))
    usage = result.get("usage") or {}
    prompt = sum(usage.get(k) or 0 for k in ("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens"))
    print(f"{model_id}: {time.time() - started:.2f}s, model {result.get('duration_api_ms')} ms, "
          f"{prompt} in / {usage.get('output_tokens')} out, limits {Limits.snapshot()}", flush=True)
    return completion(model_id, result.get("result") or "", prompt, usage.get("output_tokens") or 0)


def completion(model_id: str, content: str, prompt: int, output: int) -> dict:
    return {
        "id": f"chatcmpl-{uuid.uuid4().hex}", "object": "chat.completion", "created": int(time.time()),
        "model": model_id,
        "choices": [{"index": 0, "finish_reason": "stop",
                     "message": {"role": "assistant", "content": content}}],
        "usage": {"prompt_tokens": prompt, "completion_tokens": output, "total_tokens": prompt + output},
    }


def run_codex(messages: list) -> dict:
    # Keep all user and screen data on stdin. Never allow the client to supply CLI flags or a cwd.
    if any(not isinstance(m.get("content"), str) for m in messages):
        raise ValueError("Codex accepts text only")
    prompt = SYSTEM + "\n\n" + to_claude_content(messages)[0]["text"]
    command = [CODEX, "exec", "--ephemeral", "--ignore-user-config", "--skip-git-repo-check",
               "--sandbox", "read-only", "--json", "-c", "model_reasoning_effort=low",
               "-c", "web_search=disabled"]
    for feature in ("apps", "plugins", "hooks", "multi_agent", "shell_tool", "unified_exec"):
        command.extend(["--disable", feature])
    started = time.monotonic()
    try:
        with tempfile.TemporaryDirectory(prefix="wingfall-") as directory:
            result = subprocess.run(command + ["-"], input=prompt, cwd=directory, text=True, encoding="utf-8",
                                    stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=REQUEST_TIMEOUT_S)
    except subprocess.TimeoutExpired:
        raise TimeoutError("Codex timed out") from None
    answer, usage = None, None
    for line in result.stdout.splitlines():
        if not line.strip():
            continue
        event = json.loads(line)
        if event.get("type") == "item.completed" and event["item"].get("type") == "agent_message":
            answer = event["item"].get("text")
        elif event.get("type") == "turn.completed":
            usage = event.get("usage") or {}
        elif event.get("type") == "turn.failed":
            raise RuntimeError("Codex turn failed. Check sign-in and usage on the laptop.")
    if result.returncode or not answer or usage is None:
        raise RuntimeError("Codex did not complete. Check the installed CLI and sign-in.")
    print(f"codex: {time.monotonic() - started:.2f}s", flush=True)
    return completion("codex", answer, usage.get("input_tokens", 0), usage.get("output_tokens", 0))


class Handler(BaseHTTPRequestHandler):
    server_version = "ClaudeAdapter/1"

    def log_message(self, fmt, *args):
        pass  # requests are logged in run_claude without their content

    def reply(self, status: int, body: dict) -> None:
        data = json.dumps(body).encode()
        self.sent_status = status
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def error(self, status: int, code: str, message: str) -> None:
        self.reply(status, {"error": {"type": code, "code": code, "message": message}})

    def authorized(self) -> bool:
        sent = self.headers.get("Authorization", "")
        if TOKEN and hmac.compare_digest(sent.encode(), f"Bearer {TOKEN}".encode()):
            return True
        self.error(401, "invalid_api_key", "Use the adapter token from laptop/.env as the key.")
        return False

    def do_GET(self):
        if not self.authorized():
            return
        if self.path.rstrip("/") == "/v1/models":
            self.reply(200, {"object": "list", "data": [
                {"id": m, "object": "model", "owned_by": owner} for m, owner in MODELS.items()]})
        elif self.path.rstrip("/") == "/v1/limits":
            self.reply(200, Limits.snapshot())
        else:
            self.error(404, "not_found", "Unknown path.")

    def do_POST(self):
        started = time.monotonic()
        request_id = uuid.uuid4().hex[:8]
        log_request(f"{request_id} received bytes={self.headers.get('Content-Length') or 0}")
        try:
            self.handle_post()
        finally:
            log_request(f"{request_id} finished status={getattr(self, 'sent_status', 0)} "
                        f"seconds={time.monotonic() - started:.2f}")

    def handle_post(self):
        if not self.authorized():
            return
        if self.path.rstrip("/") != "/v1/chat/completions":
            return self.error(404, "not_found", "Unknown path.")
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            return self.error(400, "invalid_request", "Invalid Content-Length.")
        if length <= 0 or length > MAX_BODY:
            return self.error(413, "input_too_long", "Request body is missing or too large.")
        try:
            request = json.loads(self.rfile.read(length))
            model, messages = request["model"], request["messages"]
            if model not in MODELS:
                return self.error(404, "model_not_found", f"Choose one of {', '.join(MODELS)}.")
            if not isinstance(messages, list) or not messages:
                raise ValueError()
            self.reply(200, run_codex(messages) if model == "codex" else run_claude(model, messages))
        except (KeyError, ValueError, TypeError, AttributeError):
            self.error(400, "invalid_request", "Expected an OpenAI chat completion request.")
        except TimeoutError as error:
            self.error(504, "timeout", str(error))
        except OSError:
            self.error(502, "upstream_error", "Could not run the local CLI.")
        except RuntimeError as error:
            text = str(error)
            limited = "limit" in text.lower()
            self.error(429 if limited else 502, "rate_limit_exceeded" if limited else "upstream_error", text[:300])


def main() -> None:
    global TOKEN
    if not MODELS:
        sys.exit("Install and sign in to Claude Code or Codex first.")
    TOKEN = load_token()
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    if CLAUDE:
        for alias in ("sonnet", "haiku"):
            threading.Thread(target=Warm.refill, args=(alias,), daemon=True).start()
    print(f"Claude adapter on http://{HOST}:{PORT}/v1. Expose it with: tailscale serve --bg {PORT}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        for proc in Warm.ready.values():
            proc.kill()


if __name__ == "__main__":
    main()
