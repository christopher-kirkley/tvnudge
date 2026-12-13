#!/usr/bin/env python3
"""TV Nudge server: a phone-friendly control page and timed rules for the TV Nudge app.

Standard library only. Reads the same config.json as the app build (TV address, port, token) plus
"timezone" and "rules". The file is re-read whenever it changes, so rules can be edited without a
restart. The page has no login: anyone on the network who can reach it can use it.
"""
import json
import os
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import deque
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from zoneinfo import ZoneInfo

CONFIG_PATH = Path(os.environ.get("TVNUDGE_CONFIG", "/config/config.json"))
STATE_PATH = Path(os.environ.get("TVNUDGE_STATE", "/data/state.json"))
LISTEN_PORT = int(os.environ.get("TVNUDGE_LISTEN_PORT", "8080"))
INDEX_PATH = Path(__file__).with_name("index.html")

DAYS = ["mon", "tue", "wed", "thu", "fri", "sat", "sun"]
# action -> parameters passed on to the TV
ACTIONS = {
    "notify": ("text", "seconds"),
    "countdown": ("minutes", "text"),
    "cancel": (),
    "lock": ("text",),
    "unlock": (),
    "sleep": (),
    "wake": (),
    "input": ("id",),
}
# In standby the TV only answers now and then, so these keep trying for a while.
PATIENT_ACTIONS = ("wake", "input")
PATIENT_SECONDS = 25
RULE_POLL_SECONDS = 30
# A timed rule still fires this long after its time, so a TV that was briefly unreachable is not skipped.
AT_WINDOW_SECONDS = 600

events = deque(maxlen=30)


def log(text):
    stamp = datetime.now().astimezone().strftime("%Y-%m-%d %H:%M:%S")
    print(f"{stamp} {text}", flush=True)


def record(cfg, text):
    events.appendleft({"time": datetime.now(cfg.tz).strftime("%a %H:%M"), "text": text})
    log(text)


class ConfigError(Exception):
    pass


class TvError(Exception):
    pass


class Config:
    def __init__(self, raw):
        try:
            self.tv_base = f"http://{raw['tv_ip']}:{int(raw['port'])}"
            self.token = str(raw["token"])
        except (KeyError, ValueError, TypeError) as e:
            raise ConfigError(f"config.json needs tv_ip, port and token ({e})")
        try:
            self.tz = ZoneInfo(raw["timezone"]) if raw.get("timezone") else None
        except Exception:
            raise ConfigError(f"config.json: unknown timezone {raw.get('timezone')!r}")
        self.rules, self.rule_errors = parse_rules(raw.get("rules") or [])


def parse_rules(raw_rules):
    """Returns (valid rules, error messages). A bad rule is skipped, the rest still run."""
    rules, errors, seen = [], [], set()
    for i, raw in enumerate(raw_rules, 1):
        name = str(raw.get("name") or f"rule {i}") if isinstance(raw, dict) else f"rule {i}"
        try:
            if not isinstance(raw, dict):
                raise ValueError("must be an object")
            if name in seen:
                raise ValueError("another rule has the same name")
            action = raw.get("do")
            if action not in ACTIONS:
                raise ValueError(f'"do" must be one of {", ".join(ACTIONS)}')
            if action == "notify" and not raw.get("text"):
                raise ValueError('"notify" needs "text"')
            if action == "input" and not raw.get("id"):
                raise ValueError('"input" needs "id", one of the ids in the TV\'s /status')
            days = [str(d).lower()[:3] for d in raw.get("days", [])]
            if any(d not in DAYS for d in days):
                raise ValueError(f'"days" must be from {", ".join(DAYS)}')
            rule = {
                "name": name,
                "do": action,
                "days": days,
                "params": {k: raw[k] for k in ACTIONS[action] if k in raw},
            }
            if ("at" in raw) == ("after_screen_minutes" in raw):
                raise ValueError('needs exactly one of "at" or "after_screen_minutes"')
            if "at" in raw:
                hour, minute = str(raw["at"]).split(":")
                rule["at"] = (int(hour), int(minute))
                if not (0 <= rule["at"][0] < 24 and 0 <= rule["at"][1] < 60):
                    raise ValueError('"at" must be a 24-hour time like "20:15"')
            else:
                rule["after_screen_minutes"] = float(raw["after_screen_minutes"])
                if rule["after_screen_minutes"] <= 0:
                    raise ValueError('"after_screen_minutes" must be above 0')
            seen.add(name)
            rules.append(rule)
        except (ValueError, TypeError) as e:
            errors.append(f"{name}: {e}")
    return rules, errors


def describe(rule):
    when = (
        "at %02d:%02d" % rule["at"]
        if "at" in rule
        else "after %g min of screen time" % rule["after_screen_minutes"]
    )
    days = "" if not rule["days"] or len(rule["days"]) == 7 else " on " + ", ".join(rule["days"])
    what = rule["do"]
    if rule["do"] == "countdown":
        what = "%g min countdown to lock" % float(rule["params"].get("minutes", 15))
    return f"{when}{days}: {what}"


class ConfigStore:
    """Hands out the current config, re-reading the file when it changes."""

    def __init__(self, path):
        self.path = path
        self.lock = threading.Lock()
        self.mtime = None
        self.config = None
        self.error = None

    def get(self):
        with self.lock:
            try:
                mtime = self.path.stat().st_mtime
                if mtime != self.mtime:
                    self.mtime = mtime
                    self.config = Config(json.loads(self.path.read_text()))
                    self.error = None
                    log(f"config loaded: {len(self.config.rules)} rule(s)")
                    for message in self.config.rule_errors:
                        log(f"rule skipped: {message}")
            except (OSError, ValueError, ConfigError) as e:
                # Keep running on the last good config; the page shows the error.
                if str(e) != self.error:
                    log(f"config problem: {e}")
                self.error = str(e)
            if self.config is None:
                raise ConfigError(self.error)
            return self.config


def tv_call(cfg, path, params=None, patience=0):
    """Calls the TV app. With patience, an unreachable TV is tried again for that many seconds."""
    data = urllib.parse.urlencode(params or {}).encode()
    request = urllib.request.Request(cfg.tv_base + path, data=data, headers={"X-Token": cfg.token})
    deadline = time.monotonic() + patience
    while True:
        try:
            with urllib.request.urlopen(request, timeout=3 if patience else 5) as response:
                return json.loads(response.read())
        except urllib.error.HTTPError as e:
            try:
                message = json.loads(e.read()).get("error", "")
            except ValueError:
                message = ""
            raise TvError(message or f"the TV answered HTTP {e.code}")
        except (OSError, ValueError) as e:
            if time.monotonic() >= deadline:
                raise TvError(f"TV not reachable ({getattr(e, 'reason', e)})")
            time.sleep(0.5)


def perform(cfg, action, params):
    allowed = {k: v for k, v in params.items() if k in ACTIONS[action] and v not in (None, "")}
    return tv_call(cfg, "/" + action, allowed, PATIENT_SECONDS if action in PATIENT_ACTIONS else 0)


# ---- rules ----

def load_fired():
    try:
        return json.loads(STATE_PATH.read_text())
    except (OSError, ValueError):
        return {}


def save_fired(fired):
    try:
        STATE_PATH.parent.mkdir(parents=True, exist_ok=True)
        STATE_PATH.write_text(json.dumps(fired))
    except OSError as e:
        log(f"could not save {STATE_PATH}: {e}")


def rules_loop(store):
    fired = load_fired()  # rule name -> date it last fired, so each rule fires once a day
    complained = set()
    while True:
        try:
            cfg = store.get()
            now = datetime.now(cfg.tz)
            today = now.date().isoformat()
            status = None
            for rule in cfg.rules:
                name = rule["name"]
                if fired.get(name) == today:
                    continue
                if rule["days"] and DAYS[now.weekday()] not in rule["days"]:
                    continue
                try:
                    if "at" in rule:
                        at = now.replace(hour=rule["at"][0], minute=rule["at"][1], second=0, microsecond=0)
                        due = 0 <= (now - at).total_seconds() < AT_WINDOW_SECONDS
                    else:
                        if status is None:
                            status = tv_call(cfg, "/status")
                        due = status.get("screen_on_today_seconds", 0) >= rule["after_screen_minutes"] * 60
                    if not due:
                        continue
                    perform(cfg, rule["do"], rule["params"])
                except TvError as e:
                    if "at" in rule and name not in complained:
                        complained.add(name)
                        record(cfg, f'Rule "{name}" could not reach the TV: {e}')
                    continue
                complained.discard(name)
                fired[name] = today
                save_fired(fired)
                record(cfg, f'Rule "{name}" ran: {rule["do"]}')
        except ConfigError:
            pass
        except Exception as e:  # keep the loop alive whatever happens
            log(f"rules loop error: {e!r}")
        time.sleep(RULE_POLL_SECONDS)


# ---- web ----

class Handler(BaseHTTPRequestHandler):
    store = None
    server_version = "tvnudge"

    def log_message(self, fmt, *args):
        pass

    def reply(self, status, body, content_type="application/json"):
        payload = body if isinstance(body, bytes) else json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        if self.path in ("/", "/index.html"):
            self.reply(200, INDEX_PATH.read_bytes(), "text/html; charset=utf-8")
            return
        if self.path != "/api/status":
            self.reply(404, {"ok": False, "error": "not found"})
            return
        try:
            cfg = self.store.get()
        except ConfigError as e:
            self.reply(500, {"ok": False, "error": str(e)})
            return
        body = {
            "ok": True,
            "tv": None,
            "tv_error": None,
            "events": list(events),
            "rules": [{"name": r["name"], "summary": describe(r)} for r in cfg.rules],
            "config_errors": cfg.rule_errors + ([self.store.error] if self.store.error else []),
        }
        try:
            body["tv"] = tv_call(cfg, "/status")
        except TvError as e:
            body["tv_error"] = str(e)
        self.reply(200, body)

    def do_POST(self):
        action = self.path[len("/api/"):] if self.path.startswith("/api/") else None
        if action not in ACTIONS:
            self.reply(404, {"ok": False, "error": "not found"})
            return
        try:
            cfg = self.store.get()
        except ConfigError as e:
            self.reply(500, {"ok": False, "error": str(e)})
            return
        try:
            length = int(self.headers.get("Content-Length") or 0)
            params = json.loads(self.rfile.read(min(length, 16384)) or b"{}")
            if not isinstance(params, dict):
                raise ValueError
        except ValueError:
            self.reply(400, {"ok": False, "error": "body must be a JSON object"})
            return
        try:
            result = perform(cfg, action, params)
        except TvError as e:
            self.reply(502, {"ok": False, "error": str(e)})
            return
        record(cfg, f"From the control page: {action}")
        self.reply(200, {"ok": True, "tv": result})


def main():
    store = ConfigStore(CONFIG_PATH)
    try:
        store.get()
    except ConfigError as e:
        sys.exit(f"cannot start: {e}")
    Handler.store = store
    threading.Thread(target=rules_loop, args=(store,), daemon=True).start()
    log(f"control page on port {LISTEN_PORT}")
    ThreadingHTTPServer(("", LISTEN_PORT), Handler).serve_forever()


if __name__ == "__main__":
    main()
