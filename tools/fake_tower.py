#!/usr/bin/env python3
"""A fake tower for trying the app (and taking its screenshots) without the Mac.

Speaks the phone API (v1) from herder-tower's docs/mobile-api.md closely
enough for every screen: HTTPS with a self-signed ECDSA P-256 certificate,
a pairing code, bearer tokens, SSE with pings, made-up sessions, spaces,
jobs, history (markdown answers, a message with a picture), screenshots,
the brain's `work`, transcription, multipart asks with files, and 24 kHz
WAV clips (a short tone per sentence). All data is invented.

    python3 tools/fake_tower.py [--host 127.0.0.1] [--port 7899]

It prints the pairing link. From the emulator, the Mac is 10.0.2.2:

    adb shell am start -a android.intent.action.VIEW -d '"herdertower://pair?h=10.0.2.2&p=7899&c=...&fp=..."' dev.herdertower.phone
"""
import argparse, hashlib, json, math, os, queue, re, secrets, shutil, ssl, struct, subprocess, sys, tempfile, threading, time, zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs, unquote

HERE = os.path.dirname(os.path.abspath(__file__))
CERT_DIR = os.path.join(HERE, ".fake_tower")
now = lambda: int(time.time() * 1000)
T0 = now()
MIN = 60_000

CODE = f"{secrets.randbelow(10**8):08d}"
TOKENS = {}  # token -> device


def _tokens_file():
    return os.path.join(CERT_DIR, "tokens.json")


def load_tokens():
    """Paired phones survive a restart (kept beside the certificate), so a phone needn't pair again."""
    try:
        with open(_tokens_file()) as f:
            TOKENS.update(json.load(f))
    except (OSError, ValueError):
        pass


def save_tokens():
    os.makedirs(CERT_DIR, exist_ok=True)
    with open(_tokens_file(), "w") as f:
        json.dump(TOKENS, f)
SUBS = []  # (queue, voice)
LINK_HOST = ["10.0.2.2", 7899]
CLIPS = {}
LOCK = threading.Lock()

# --- Pictures: simple page mock-ups drawn as PNGs (no image files in the repo) ---

def png(w, h, rects, bg):
    """A PNG of size w x h: background bg, then (x, y, w, h, rgb) rectangles."""
    px = [bytearray(bg * w) for _ in range(h)]
    for (x, y, rw, rh, c) in rects:
        for yy in range(max(0, y), min(h, y + rh)):
            row = px[yy]
            for xx in range(max(0, x), min(w, x + rw)):
                row[xx * 3:xx * 3 + 3] = bytes(c)
    raw = b"".join(b"\x00" + bytes(r) for r in px)
    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xffffffff)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b"")

def page(accent, dark=False):
    """A web page mock-up: header, a hero, three cards, lines of text."""
    bg = (18, 20, 28) if dark else (246, 244, 240)
    fg = (40, 44, 60) if dark else (225, 222, 216)
    w, h = 360, 460
    r = [(0, 0, w, 44, accent), (16, 14, 80, 16, (255, 255, 255)), (250, 14, 94, 16, (255, 255, 255)),
         (16, 64, 328, 120, fg), (32, 92, 180, 18, accent), (32, 120, 240, 10, (150, 150, 160)), (32, 138, 200, 10, (150, 150, 160)),
         (32, 160, 90, 14, accent)]
    for i in range(3):
        r += [(16 + i * 112, 200, 104, 120, fg), (26 + i * 112, 212, 84, 52, accent), (26 + i * 112, 274, 70, 8, (150, 150, 160)), (26 + i * 112, 290, 50, 8, (150, 150, 160))]
    for i in range(6):
        r += [(16, 340 + i * 18, 300 - (i % 3) * 40, 8, (160, 160, 170))]
    return png(w, h, r, bg)

SHOT_PICS = {
    "1794160000001-checkout.png": page((88, 120, 220)),
    "1794160000002-dashboard.png": page((40, 160, 140), dark=True),
    "1794160000003-onboarding.png": page((210, 110, 60)),
}
ATTACHMENT = page((200, 80, 120))

# --- Made-up tower data ---

STATE = {
    "version": 1, "updated_ms": now(), "pid": os.getpid(), "running": True, "phase": "idle",
    "mode": "ptt", "mic": "closed", "armed": False, "transcribing": False, "speaking": False, "announcing": False, "muted": False,
    "brain": "done", "brain_app": "claude-code", "hearing": "", "heard": "", "heard_ms": 0,
    "said": "Web finished the checkout page. Api is waiting for your answer.", "said_ms": now() - 2 * MIN, "alerts": [],
    "agents": [
        {"address": "t3", "name": "api", "status": "blocked", "app": "claude-code", "account": "studio"},
        {"address": "t5", "name": "web", "status": "working", "app": "claude-code", "account": "main"},
        {"address": "t7", "name": "docs", "status": "working", "app": "claude-code", "account": "main"},
        {"address": "vps/t2", "name": "deploy", "status": "idle", "app": "codex"},
        {"address": "t9", "name": "infra-bot", "status": "working", "app": "codex", "account": "main"},
        {"address": "t11", "name": "qfix-ask", "status": "working", "app": "claude-code", "account": "main"},
    ],
    "error": "", "talk_key": "ctrl", "voice": "af_bella", "stt_model": "fake", "lan": "", "phone": None,
    "screenshots": [], "work": None, "questions": [], "question_policy": "normal", "behaviors": None,
}
SHOTS = [
    {"id": "1794160000003-onboarding.png", "at": T0 - 4 * MIN, "session": "t5", "name": "web", "space": "Storefront", "account": "main", "job": "j1", "caption": "The new onboarding page, three steps"},
    {"id": "1794160000002-dashboard.png", "at": T0 - 25 * MIN, "session": "t7", "name": "docs", "space": "Storefront", "account": "main", "job": None, "caption": "Dashboard in dark mode"},
    {"id": "1794160000001-checkout.png", "at": T0 - 70 * MIN, "session": "t5", "name": "web", "space": "Storefront", "account": "main", "job": "j1", "caption": "Checkout with the new payment step"},
]
for s in SHOTS:
    s["path"] = "/tower/attachments/screenshots/" + s["id"]
    s["url"] = "/v1/screenshots/" + s["id"]
STATE["screenshots"] = SHOTS
HISTORY = [
    {"at": T0 - 95 * MIN, "kind": "request", "text": "[voice] what's everyone doing?"},
    {"at": T0 - 94 * MIN, "kind": "answer", "text": "Three sessions are busy:\n- **web** builds the checkout page\n- **api** is migrating the orders table\n- **docs** updates the guides\n\nDeploy is idle."},
    {"at": T0 - 80 * MIN, "kind": "job", "session": "t5", "name": "web", "space": "Storefront", "status": "working", "text": "build the checkout page", "account": "main"},
    {"at": T0 - 70 * MIN, "kind": "screenshot", "session": "t5", "name": "web", "space": "Storefront", "account": "main", "id": SHOTS[2]["id"], "caption": SHOTS[2]["caption"], "path": SHOTS[2]["path"], "text": SHOTS[2]["caption"]},
    {"at": T0 - 40 * MIN, "kind": "summary", "session": "vps/t2", "name": "deploy", "space": "Infra", "text": "Deployed v2.3 to staging; health checks green."},
    {"at": T0 - 12 * MIN, "kind": "request", "text": "[Image #1] the spacing on this page looks off, can web fix it?", "attachments": ["/tower/attachments/1794160000000-phone/1-page.png"]},
    {"at": T0 - 11 * MIN, "kind": "answer", "text": "Yes: the cards sit too close to the hero. I've asked **web** to add `24px` above them and to send a screenshot when it's done."},
    {"at": T0 - 4 * MIN, "kind": "screenshot", "session": "t5", "name": "web", "space": "Storefront", "account": "main", "id": SHOTS[0]["id"], "caption": SHOTS[0]["caption"], "path": SHOTS[0]["path"], "text": SHOTS[0]["caption"]},
    {"at": T0 - 3 * MIN, "kind": "job", "session": "t3", "name": "api", "space": "Storefront", "status": "blocked", "text": "wants to run the migration on staging", "account": "studio"},
    {"at": T0 - 2 * MIN, "kind": "answer", "text": "Web finished the onboarding page [shot:1794160000003-onboarding.png]\n\n**api** is waiting for you: it wants to run the migration on staging."},
]
JOBS = [
    {"job": "j2", "session": "t3", "name": "api", "space": "Storefront", "account": "studio", "status": "blocked", "asked": "Migrate the orders table", "summary": "", "started_ms": T0 - 30 * MIN, "updated_ms": T0 - 3 * MIN},
    {"job": "j1", "session": "t5", "name": "web", "space": "Storefront", "account": "main", "status": "working", "asked": "Build the checkout and onboarding pages", "summary": "", "started_ms": T0 - 80 * MIN, "updated_ms": T0 - 4 * MIN},
    {"job": "j3", "session": "t7", "name": "docs", "space": "Storefront", "account": "main", "status": "working", "asked": "Update the setup guide", "summary": "", "started_ms": T0 - 20 * MIN, "updated_ms": T0 - 5 * MIN},
    {"job": "j0", "session": "vps/t2", "name": "deploy", "space": "Infra", "account": None, "status": "done", "asked": "Deploy v2.3 to staging", "summary": "Deployed; health checks green.", "started_ms": T0 - 60 * MIN, "updated_ms": T0 - 40 * MIN},
]

# PRs the sessions opened (herder-tower docs/mobile-api.md, "PRs"): one of each state; all invented, nothing reaches GitHub.
def _pr(repo, n, title, base, head, checks, session, name, space, found_min, mergeable="mergeable", waiting=False, state="open", merged_by=None, draft=False):
    failing = [c for c, ok in checks if ok is False]
    pending = [c for c, ok in checks if ok is None]
    cs = "none" if not checks else "failing" if failing else "pending" if pending else "passing"
    return {"repo": repo, "number": n, "url": f"https://github.com/{repo}/pull/{n}", "title": title, "base": base, "head": head,
            "head_sha": hashlib.sha1(f"{repo}{n}".encode()).hexdigest(), "state": state, "draft": draft, "mergeable": mergeable,
            "checks": {"state": cs, "failing": failing, "pending": pending, "passed": len(checks) - len(failing) - len(pending), "total": len(checks)},
            "session": session, "name": name, "space": space, "waiting": waiting, "found_ms": T0 - found_min * MIN, "checked_ms": T0 - found_min * MIN + 30_000,
            "closed_ms": None if state == "open" else T0 - (found_min - 5) * MIN, "merged_by": merged_by}


PRS = {f"{p['repo']}#{p['number']}": p for p in [
    _pr("example/web", 40, "docs: the setup guide for the new checkout", "dev", "docs-checkout", [("CI / build", True)], "t7", "docs", "Storefront", 90, state="merged", merged_by="mac"),
    _pr("example/web", 41, "spike: a second payment provider", "dev", "spike-pay", [("CI / build", True)], "t5", "web", "Storefront", 85, state="closed"),
    _pr("example/web", 12, "chore: bump the UI kit to 4.0", "main", "deps-ui-4", [("CI / build", True), ("CI / test", True)], "t5", "web", "Storefront", 50, mergeable="conflicting"),
    _pr("example/api", 88, "fix: retry uploads that time out", "dev", "retry-uploads", [("CI / build", True), ("CI / test", True), ("CI / lint", None), ("e2e", None), ("deploy preview", None)], "t3", "api", "Storefront", 9),
    # Behind dev, still mergeable (the repo doesn't require it up to date): "Bring up to date" beside Merge.
    dict(_pr("example/api", 91, "feat: export orders as CSV", "dev", "orders-csv", [("CI / build", True), ("CI / test", True), ("CI / lint", True)], "t3", "api", "Storefront", 7, waiting=True), merge_state="behind"),
    _pr("example/mediaroom", 1250, "release: support tickets can open a new request beside an open one", "main", "dev",
        [("CI / build", True), ("CI / test", True), ("CI / lint", False), ("e2e", True), ("deploy preview", True)], "t9", "b2c tickets mediaroom", "Infra", 5, waiting=True),
]}
PROD = {"main", "master", "prod", "production", "release", "live"}


def pr_gate(p):
    blocked = ("It's merged already." if p["state"] == "merged" else "It's closed." if p["state"] == "closed" else
               "It's a draft: mark it ready for review first." if p["draft"] else
               f"It has conflicts with {p['base']}: they need resolving first." if p["mergeable"] == "conflicting" else None)
    c = p["checks"]
    needs = None
    if c["state"] == "failing":
        n = len(c["failing"])
        needs = f"{n} check{'' if n == 1 else 's'} failing: {', '.join(c['failing'])}. Merge anyway only if you know the failure is unrelated."
    warnings = []
    if p["base"].lower() in PROD:
        warnings.append(f"It merges into {p['base']}: that ships to production.")
    if c["state"] == "pending":
        k = len(c["pending"])
        warnings.append(f"{k} check{' is' if k == 1 else 's are'} still running.")
    if c["state"] == "none":
        warnings.append("No checks ran on it.")
    if p["mergeable"] == "unknown" and p["state"] == "open":
        warnings.append("GitHub hasn't worked out yet whether it merges cleanly.")
    if (p.get("score") or {}).get("needs_review"):
        warnings.append(p["score"]["line"])
    imp = p.get("impact")
    if imp and impact_breaking(imp):
        warnings.append(impact_line(imp).rstrip(".") + ".")
    v = p.get("validation") or {}
    if v.get("checks") and not all(c["status"] == "passed" for c in v["checks"]):
        warnings.append(f"Planned checks not all passed: {missing_line(v)}.")
    return {"can": blocked is None, "blocked": blocked, "needs_override": needs, "warnings": warnings}


CHECK_WORD = {"passed": "passed", "failed": "failed", "not_run": "not run"}


def missing_line(v):
    """The planned checks not passed, as the tower's Validation::missing_line: "c2 <what, cut to 60> (not run), …"."""
    short = lambda c: f"{c['id']} {c['what'][:60].rstrip()}{'…' if len(c['what']) > 60 else ''}"
    return ", ".join(f"{short(c)} ({CHECK_WORD.get(c['status'], 'not reported yet')})" for c in v["checks"] if c["status"] != "passed")


def thing_said(t):
    """Thing::said: "renames formatTotal to formatAmount", "removes the field x"."""
    what = t["name"] if t["kind"] in ("function", "type") else f"the {'config key' if t['kind'] == 'config' else t['kind']} {t['name']}"
    if t["change"] == "renamed" and t.get("renamed_to"):
        return f"renames {what} to {t['renamed_to']}"
    return {"signature": f"changes the signature of {what}", "unread": f"stops reading {what}"}.get(t["change"], f"removes {what}")


def impact_breaking(i):
    """Impact::breaking: per thing used, who uses it (another repo first, then a use in a function), then each breaks report."""
    out = []
    for t in i["things"]:
        users = sorted([d for d in i["dependents"] if d["uses"] == t["name"]], key=lambda d: (d["repo"].lower() == i.get("repo", "").lower(), not d.get("within")))
        if users:
            d = users[0]
            more = f" and {len(users) - 1} more" if len(users) > 1 else ""
            out.append(f"{thing_said(t)}, used by {d['repo']} {d['file']}:{d['line']}{' in ' + d['within'] if d.get('within') else ''}{more}")
    return out + [r["text"] for r in i["reports"] if r["verdict"] == "breaks"]


def impact_line(i):
    """Impact::line: the warning, or that nothing outside depends on it."""
    b = impact_breaking(i)
    if b:
        return "Breaking change: " + "; ".join(b[:2]) + (f"; and {len(b) - 2} more" if len(b) > 2 else "")
    n = len(i["things"])
    what = "no name others can use changes" if n == 0 else thing_said(i["things"][0]) if n == 1 else f"{n} things others could use change"
    clean = next((f"; checked: {r['text']}" for r in reversed(i["reports"]) if r["verdict"] == "clean"), "")
    k = len(i["searched"])
    return f"Nothing outside depends on what it changes ({what}; searched {k} repo{'' if k == 1 else 's'}{clean})"


MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]


def when_local(ms):
    """releases::when: "14:20" today, "Nov 12 14:20" another day, in this Mac's local time."""
    t, n = time.localtime(ms / 1000), time.localtime(now() / 1000)
    hm = f"{t.tm_hour:02d}:{t.tm_min:02d}"
    return hm if (t.tm_year, t.tm_yday) == (n.tm_year, n.tm_yday) else f"{MONTHS[t.tm_mon - 1]} {t.tm_mday} {hm}"


def repo_track_view(r):
    """A repo's track as the tower's Track::view writes it: on_prod, on_dev_not_prod, lines, each change's stage_line."""
    nums = lambda l: ", ".join(f"#{n}" for n in l)
    on_prod = []
    for c in r["changes"]:
        if c["stage"] == "released":
            at = c.get("released_ms") or 0
            g = next((x for x in on_prod if x["since_ms"] == at), None)
            if g:
                g["prs"].append(c["number"])
            else:
                on_prod.append({"since_ms": at, "prs": [c["number"]]})
    on_prod.sort(key=lambda x: -x["since_ms"])
    dev = [c["number"] for c in r["changes"] if c["stage"] in ("merged", "deployed")]
    lines = [f"On {r['prod']} since {when_local(g['since_ms'])}: {nums(g['prs'])}" for g in on_prod]
    if dev:
        lines.append(f"On {r['dev']}, not on {r['prod']}: {nums(dev)}")
    for rel in r["releases"]:
        if rel["state"] == "open":
            lines.append(f"Release under way: #{rel['number']} {rel['head']} → {rel['base']}" + (f", carries {nums(rel['carried'])}" if rel["carried"] else ""))
    opened = [c["number"] for c in r["changes"] if c["stage"] == "open"]
    if opened:
        lines.append(f"Open: {nums(opened)}")
    lines += [f"#{c['number']} went to {c['base']} without {r['dev']} first, against the dev-then-prod rule" for c in r["changes"] if c.get("skipped_dev")]

    def stage_line(c):
        since = lambda k: f" since {when_local(c[k])}" if c.get(k) else ""
        return {"open": f"open, into {c['base']}", "merged": f"merged into {r['dev']}{since('merged_ms')}, not deployed yet",
                "deployed": f"on {r['dev']} (deployed{since('deployed_ms')})",
                "released": f"on {r['prod']}{since('released_ms')}, straight from its branch" if c.get("skipped_dev")
                else f"on {r['prod']}{since('released_ms')}" + (f" (release #{c['release']})" if c.get("release") else "")}.get(c["stage"], "closed without merging")
    return dict(r, lines=lines, on_prod=on_prod, on_dev_not_prod=dev, changes=[dict(c, stage_line=stage_line(c)) for c in r["changes"]])


def track_view(space, repos):
    """Track::view: the repos and the summary, "prod 14:20 · 1 on dev"."""
    rv = [repo_track_view(r) for r in repos]
    last = max((g["since_ms"] for r in rv for g in r["on_prod"]), default=None)
    on_dev = sum(len(r["on_dev_not_prod"]) for r in rv)
    opened = sum(1 for r in rv for c in r["changes"] if c["stage"] == "open")
    parts = ([f"prod {when_local(last)}"] if last else []) + ([f"{on_dev} on dev"] if on_dev else [])
    if opened and not parts:
        parts.append(f"{opened} PR{'' if opened == 1 else 's'} open")
    return {"space": space, "summary": " · ".join(parts), "checked_ms": now() - 2 * MIN, "repos": rv}


def fake_releases(stage):
    """The release tracks (feature releases), as FAKE_RELEASES says: first (one release carried #829, #830 on dev) or second (the default)."""
    def ch(repo, n, title, base, stage_, merged=None, deployed=None, released=None, release=None, skipped=False):
        m = lambda mins: T0 - mins * MIN if mins is not None else None
        return {"number": n, "title": title, "url": f"https://github.com/{repo}/pull/{n}", "base": base, "stage": stage_,
                "merged_ms": m(merged), "deployed_ms": m(deployed), "released_ms": m(released), "release": release, "skipped_dev": skipped}

    def rel(repo, n, state, carried, merged=None):
        return {"number": n, "title": f"Release: dev into main #{n}", "url": f"https://github.com/{repo}/pull/{n}", "head": "dev", "base": "main",
                "state": state, "merged_ms": T0 - merged * MIN if merged is not None else None, "carried": carried}
    mr = "example/mediaroom"
    if stage == "first":
        changes = [ch(mr, 829, "feat: the tour's voice clips", "dev", "released", merged=130, deployed=125, released=90, release=840),
                   ch(mr, 830, "fix: clip volume on Android", "dev", "deployed", merged=70, deployed=65)]
        releases = [rel(mr, 840, "merged", [829], merged=90)]
    else:
        changes = [ch(mr, 830, "fix: clip volume on Android", "dev", "released", merged=70, deployed=65, released=25, release=841),
                   ch(mr, 850, "hotfix: the clips' CDN URL", "main", "released", merged=40, released=40, skipped=True),
                   ch(mr, 829, "feat: the tour's voice clips", "dev", "released", merged=130, deployed=125, released=90, release=840),
                   ch(mr, 832, "feat: a skip button on each step", "dev", "deployed", merged=15, deployed=11),
                   ch(mr, 831, "chore: clip file names", "dev", "merged", merged=4),
                   ch(mr, 833, "feat: the tour's progress bar", "dev", "open")]
        releases = [rel(mr, 842, "open", [832]), rel(mr, 841, "merged", [830], merged=25), rel(mr, 840, "merged", [829], merged=90)]
    isa = track_view("isa", [{"repo": mr, "dev": "dev", "prod": "main", "changes": changes, "releases": releases,
                              "deployed": {"sha": "3f2c1aa", "at_ms": T0 - 11 * MIN, "environment": "dev"}}])
    ef = "example/eyzflow"
    anna = track_view("Anna", [{"repo": ef, "dev": "dev", "prod": "main",
                                "changes": [ch(ef, 1201, "feat: support pictures on cases", "dev", "released", merged=9 * 60, deployed=8 * 60 + 50, released=8 * 60 + 5, release=1210)],
                                "releases": [rel(ef, 1210, "merged", [1201], merged=8 * 60 + 5)]}])
    return {"isa": isa, "Anna": anna}


def check(i, what, how, evidence, status="planned", proof=None, by=None, mins=None):
    c = {"id": f"c{i}", "what": what, "how": how, "evidence": evidence, "status": status}
    if proof:
        c.update(proof=proof, by=by or "s5", at_ms=T0 - (mins or 30) * MIN)
    return c


def pr_view(p):
    return dict(p, key=f"{p['repo']}#{p['number']}", merge=pr_gate(p))


for k, p in PRS.items():
    HISTORY.append({"at": p["found_ms"], "kind": "pr", "id": k, "session": p["session"], "name": p["name"], "space": p["space"], "text": p["title"]})
HISTORY.sort(key=lambda e: e["at"])
PR_TOKENS = {}  # token -> (device id, key, head sha, expires)
# FAKE_PR_MERGE_FAIL=1: the first merge is refused by "GitHub" (409 merge_failed), to see the retry card.
PR_FAIL_NEXT = [bool(os.environ.get("FAKE_PR_MERGE_FAIL"))]


def pr_changed(key, op="update"):
    """A PR changed: its `pr` event, and its chip's chat message again (the same id, updated)."""
    p = PRS[key]
    p["checked_ms"] = now()
    publish("pr", {"op": op, "pr": pr_view(p)})
    for i, e in enumerate(HISTORY):
        if e["kind"] == "pr" and e.get("id") == key:
            publish("chat", {"op": "update", "message": chat_message(e, i + 1)})


def pr_life():
    """#88's checks finish passing a while after the start, and its session then waits on the merge."""
    time.sleep(float(os.environ.get("FAKE_PR_CHECKS_S", "40")))
    p = PRS["example/api#88"]
    p["checks"] = {"state": "passing", "failing": [], "pending": [], "passed": 5, "total": 5}
    p["waiting"] = True
    print("PR example/api#88: checks passed, waiting", flush=True)
    pr_changed("example/api#88")


CI_LOOKED = threading.Event()


def ci_fixed(after_s):
    """FAKE_CI_FIXED_S=<s>: the failing PR's session pushes its fix that long after a merge sheet first looks at it (#1277 on the merge card,
    whose e2e fails from that look; #1250 without the Quiet Tower, failing from the start): a new commit, every check passing (20 Nov: a PR's
    merge card kept "Merge anyway" after this). A merge sheet at "Merge anyway" then looks again."""
    CI_LOOKED.wait()
    time.sleep(after_s)
    key = next(k for n in ("#1277", "#1250") for k in PRS if k.endswith(n))
    p = PRS[key]
    p["head_sha"] = hashlib.sha1(f"{key} fixed {now()}".encode()).hexdigest()
    n = p["checks"]["total"]
    p["checks"] = {"state": "passing", "failing": [], "pending": [], "passed": n, "total": n}
    print(f"PR {key}: the fix landed, checks pass", flush=True)
    pr_changed(key)


def prs_route(h, method, seg, dev, b):
    if seg == ["prs"] and method == "GET":
        day = now() - 86400_000
        ps = [p for p in PRS.values() if p["state"] == "open" or (p["closed_ms"] or 0) >= day]
        ps.sort(key=lambda p: (p["state"] != "open", not p["waiting"], -p["found_ms"]))
        return h.send(200, {"prs": [pr_view(p) for p in ps]})
    if len(seg) < 4:
        return h.err(404, "not_found", "no such path")
    key = f"{seg[1]}/{seg[2]}#{seg[3]}"
    p = PRS.get(key)
    if p is None:
        return h.err(404, "no_pr", "no PR the tower knows by that name")
    if len(seg) == 4 and method == "GET":
        return h.send(200, {"pr": pr_view(p)})
    if seg[4:] == ["confirm"] and method == "POST":
        if p.pop("conflicts_on_look", False):
            p["mergeable"] = "conflicting"
        if p.pop("fails_on_look", False):
            p["checks"] = {"state": "failing", "failing": ["e2e"], "pending": [], "passed": p["checks"]["total"] - 1, "total": p["checks"]["total"]}
        if p["checks"]["state"] == "failing":
            CI_LOOKED.set()
            p["checked_ms"] = now()  # asked GitHub just now (a phone keeps the newest copy it has)
        tok = secrets.token_hex(12)
        PR_TOKENS[tok] = (dev["id"], key, p["head_sha"], now() + 2 * MIN)
        g = pr_gate(p)
        return h.send(200, {"token": tok, "expires_ms": now() + 2 * MIN, "pr": pr_view(p), "method": "squash", **g})
    if seg[4:] == ["resolve"] and method == "POST":
        # The user's "Resolve conflicts": its session is asked; some seconds on it pushes the fix and GitHub says it merges cleanly.
        behind = p.get("merge_state") == "behind"
        if p["state"] != "open" or (p["mergeable"] != "conflicting" and not behind):
            return h.err(409, "not_resolvable", f"PR #{p['number']} has no conflicts GitHub knows of")
        doing = f"bringing it up to date with {p['base']}" if behind and p["mergeable"] != "conflicting" else f"resolving its conflicts with {p['base']}"
        f = p.get("fix")
        if f and not f.get("back"):
            return h.send(200, {"asked": False, "line": f"Being fixed by {p['name']}: {doing}.", "fix": f, "pr": pr_view(p)})
        p["fix"] = {"what": "behind" if doing.startswith("bringing") else "conflicts", "to": p["session"], "to_name": p["name"], "asked_ms": now(), "tries": (f or {}).get("tries", 0) + 1, "back": None}
        print(f"PR {key}: {p['session']} asked to resolve its conflicts with {p['base']}", flush=True)
        pr_changed(key, "update")

        def fixed():
            time.sleep(int(os.environ.get("FAKE_RESOLVE_S", "40")))
            p.update(mergeable="mergeable", merge_state="clean", fix=None, checked_ms=now())
            pr_changed(key, "update")
        threading.Thread(target=fixed, daemon=True).start()
        return h.send(200, {"asked": True, "line": f"Being fixed by {p['name']}: {doing}.", "fix": p["fix"], "pr": pr_view(p)})
    if seg[4:] == ["merge"] and method == "POST":
        d = json.loads(b or b"{}")
        t = PR_TOKENS.pop(d.get("token", ""), None)
        if not t or t[0] != dev["id"] or t[1] != key or t[3] < now():
            return h.err(403, "bad_token", "confirm first (POST …/confirm): the token is missing, used, for another PR or device, or older than two minutes")
        g = pr_gate(p)
        if g["blocked"]:
            return h.err(409, "blocked", g["blocked"])
        if t[2] != p["head_sha"]:
            return h.err(409, "changed", "New commits since you confirmed: look again.")
        if g["needs_override"] and not d.get("override"):
            return h.err(409, "needs_override", g["needs_override"])
        if PR_FAIL_NEXT[0]:
            PR_FAIL_NEXT[0] = False
            return h.err(409, "merge_failed", "At least 1 approving review is required by reviewers with write access.")
        p.update(state="merged", merged_by=f"phone:{dev['id']}", closed_ms=now(), waiting=False)
        print(f"PR {key} merged from {dev['name']} (override={bool(d.get('override'))})", flush=True)
        pr_changed(key, "closed")
        # A merge card goes a moment after the last of its PRs is merged, as with the tower.
        for card in [c for c in DECISIONS.values() if c["kind"] == "merge" and c.get("prs")]:
            refs = [PRS.get(f"{r['repo']}#{r['number']}") for r in card["prs"]]
            if p in refs and all(r and r["state"] == "merged" for r in refs):
                threading.Timer(1.5, d_close, (card, "answered", "merged")).start()
        add_history({"at": now(), "kind": "watch", "session": p["session"], "name": p["name"],
                     "text": f"{p['session']} ({p['name']}): the user merged PR #{p['number']} into {p['base']} ({p['repo']}) from the phone."})
        return h.send(200, {"merged": True, "pr": pr_view(p)})
    return h.err(404, "not_found", "no such path")


FOCUS = [None]
ROUTE = {}  # device id -> "phone" | "mac"
SPACES = [("Storefront", ["t3", "t5", "t7"], "The shop: checkout, onboarding and the orders API."), ("Infra", ["vps/t2", "t9"], None)]
SCREEN = """╭─ Claude Code ────────────────────────╮
│ Bash command                                   │
│   npm run migrate -- --env staging             │
│ Do you want to proceed?                        │
│ ❯ 1. Yes                                       │
│   2. No, and tell Claude what to do differently │
╰────────────────────────────────────────────────╯"""


def spaces():
    rows = []
    for name, sess, agenda in SPACES:
        ss = [{"address": a["address"], "name": a["name"], "status": a["status"], "account": a.get("account")} for a in STATE["agents"] if a["address"] in sess]
        rows.append({"space": name, "focus": FOCUS[0] == name, "agenda": agenda, "unread": 2 if name == "Infra" else 0,
                     "running_jobs": sum(1 for j in JOBS if j["space"] == name and j["status"] in ("working", "blocked")),
                     "sessions": ss, "last_activity_ms": now() - (2 * MIN if name == "Storefront" else 40 * MIN)})
    return {"focus": FOCUS[0], "spaces": rows}


def tone(ms, hz):
    rate = 24000
    n = rate * ms // 1000
    pcm = b"".join(struct.pack("<h", int(6000 * math.sin(2 * math.pi * hz * i / rate) * min(1, i / 600, (n - i) / 600))) for i in range(n))
    return b"RIFF" + struct.pack("<I", 36 + len(pcm)) + b"WAVEfmt " + struct.pack("<IHHIIHH", 16, 1, 1, rate, rate * 2, 2, 16) + b"data" + struct.pack("<I", len(pcm)) + pcm


def speech(text, fallback_hz):
    """A sentence as 24 kHz mono WAV: spoken with macOS `say` when FAKE_SAY is set (real speech, like Kokoro's), else a tone.
    Returns (wav, ms)."""
    if os.environ.get("FAKE_SAY") and shutil.which("say"):
        with tempfile.NamedTemporaryFile(suffix=".wav") as f:
            subprocess.run(["say", "-o", f.name, "--data-format=LEI16@24000", text], check=True)
            wav = open(f.name, "rb").read()
        # `say` writes extra chunks (FLLR); the phone walks chunks, so it is passed on as is.
        data = wav.find(b"data")
        n = struct.unpack("<I", wav[data + 4:data + 8])[0] if data > 0 else 0
        return wav, n * 1000 // 48000
    ms = 400 + 40 * len(text)
    return tone(min(ms, 2500), fallback_hz), min(ms, 2500)


# Throttling, to reproduce a slow tower or Wi-Fi: FAKE_LATE_MS makes every other sentence arrive that long
# after the previous one has finished playing (the tower still synthesizing); FAKE_AUDIO_DELAY_MS delays
# serving each clip.
# Long questions full of a plan's codes, all invented: a library that lends garden tools.
FILL_TITLES = [
    "Should overdue reminders also go to people who borrowed only once?",
    "Your q4 answer (one reminder per tool) breaks the q9 limit (h12): 31 letters a week against 20. Send one letter per person instead, or raise the limit?",
    "PR 3 (#57) on its last build (h21): the shelf map now opens in one step instead of three. Take it as done?",
    "Two choices are left for the tool shelf: L2-05 as its own page hidden behind a switch, or a line on the front page; and the label printer for every branch, or only for the main one?",
    "Print the new shelf labels now?",
]
LATE_MS = int(os.environ.get("FAKE_LATE_MS", "0"))
AUDIO_DELAY_MS = int(os.environ.get("FAKE_AUDIO_DELAY_MS", "0"))


def publish(event, data, voice_only=False):
    with LOCK:
        for q, voice in list(SUBS):
            if voice or not voice_only:
                q.put((event, data))


def set_state(**kw):
    STATE.update(kw)
    STATE["version"] += 1
    STATE["updated_ms"] = now()
    publish("state", dict(STATE))


def whisper(wav):
    """Real words for a take, when FAKE_WHISPER_MODEL names a whisper.cpp model and whisper-cli is installed; else None."""
    model, cli = os.environ.get("FAKE_WHISPER_MODEL"), shutil.which("whisper-cli")
    if not model or not cli:
        return None
    with tempfile.NamedTemporaryFile(suffix=".wav") as f:
        f.write(wav)
        f.flush()
        r = subprocess.run([cli, "-m", model, "-f", f.name, "-nt", "-np"], capture_output=True, text=True, timeout=30)
    text = re.sub(r"\[[A-Z_ ]+\]|\((?:silence|music|noise)\)", "", " ".join(r.stdout.split()), flags=re.I).strip()
    print(f"transcribed: {text!r}", flush=True)
    return text


def chat_message(e, i):
    """A history entry as a message of the main chat thread (GET /v1/chat, event chat), as docs/mobile-api.md."""
    kind = e["kind"]
    role = {"request": "user", "answer": "tower", "act": "tower", "screenshot": "screenshots", "pr": "pr"}.get(kind, "event")
    atts = []
    for n, path in enumerate(e.get("attachments", []), 1):
        name = path.rsplit("/", 1)[-1]
        k = "image" if name.lower().endswith((".png", ".jpg", ".jpeg", ".webp", ".gif")) else "video" if name.lower().endswith((".mp4", ".mov")) else "file"
        atts.append({"n": n, "kind": k, "name": name, "path": path, "url": "/v1/attachments/" + "/".join(path.split("/")[-2:]) if k == "image" else None})
    m = {"id": f"h{i}", "at": e["at"], "updated_at": e["at"], "role": role, "kind": kind, "text": e.get("text", "") if kind != "screenshot" else "",
         "source": e.get("source", "phone:d_fake" if role == "user" else "tower"), "attachments": atts, "screenshots": []}
    for k in ("session", "name", "account", "status", "space", "from", "from_name", "to_name"):
        if k in e:
            m[k] = e[k]
    if kind == "behavior":
        m["diff"] = e.get("diff", "")
    if kind == "act":
        m["act"] = ACTS.get(e["id"])
        m["text"] = (m["act"] or {}).get("closing") or (m["act"] or {}).get("line", "")
    if kind == "pr":
        p = PRS.get(e["id"])
        m["space"] = e.get("space")
        m["pr"] = pr_view(p) if p else {"key": e["id"], "title": e.get("text", "")}
        if p:
            m["updated_at"] = max(p["checked_ms"], e["at"])
    if kind == "screenshot":
        s = next((x for x in SHOTS if x["id"] == e["id"]), {"id": e["id"]})
        m["screenshots"] = [{k: s.get(k) for k in ("id", "caption", "session", "name", "account", "at")} | {"url": "/v1/screenshots/" + e["id"]}]
    return m


def thread():
    return [chat_message(e, i + 1) for i, e in enumerate(HISTORY) if e["kind"] in ("request", "answer", "act", "watch", "alert", "summary", "screenshot", "answered", "behavior", "pr") or (e["kind"] == "job" and e.get("status") in ("done", "blocked"))]


def add_history(e):
    HISTORY.append(e)
    publish("history", e)
    publish("chat", {"op": "add", "message": chat_message(e, len(HISTORY))})


HUSHED = [False]


def speak(sentences):
    """Speaks sentence by sentence. A hush stops `speaking`, but the turn's later clips are still announced
    (as a slow brain might), so the phone's own "ignore the rest of this turn" is exercised."""
    voice = any(v for _, v in SUBS)
    HUSHED[0] = False
    if not STATE.get("muted"):
        set_state(phase="speaking", speaking=True)
    for i, s in enumerate(sentences):
        ms = 1200
        # Muted (`tower mute`): the words still land in the state and the chat, but nothing is said.
        if voice and not STATE.get("muted"):
            cid = f"a{secrets.token_hex(3)}"
            CLIPS[cid], ms = speech(s, 440 + 60 * i)
            publish("audio", {"id": cid, "kind": "reply", "text": s, "ms": ms, "url": f"/v1/audio/{cid}", "at_ms": now()}, voice_only=True)
            print(f"clip {cid}: {ms} ms", flush=True)
        set_state(said=" ".join(sentences[: i + 1]), said_ms=now())
        # Like the real tower, the next sentence is usually ready before this one ends; throttled, every other one is late.
        time.sleep((ms + LATE_MS) / 1000 if LATE_MS and i % 2 == 0 else min(1.2, ms / 1000 * 0.7))
    set_state(phase="idle", speaking=False, said=" ".join(sentences), said_ms=now())
    HUSHED[0] = False


def reply_to(text, attachments=(), space=None):
    e = {"at": now(), "kind": "request", "text": "[voice] " + text}
    if attachments:
        e["attachments"] = list(attachments)
    if space:
        e["space"] = space
    add_history(e)
    if any(v for _, v in SUBS) and not STATE.get("muted"):
        cid = f"a{secrets.token_hex(3)}"
        CLIPS[cid] = tone(300, 660)
        publish("audio", {"id": cid, "kind": "ack", "text": "Okay.", "ms": 300, "url": f"/v1/audio/{cid}"}, voice_only=True)
    t = now()
    set_state(phase="thinking", work={"word": "Thinking", "detail": "", "since_ms": t, "at_ms": t, "done_ms": 0})
    time.sleep(1.5)
    set_state(work={"word": "Reading", "detail": "web", "since_ms": t, "at_ms": now(), "done_ms": 0})
    time.sleep(2.5)
    said = brain_behavior(text)
    shown = None
    if said:
        answer = [said]
    elif QUIET[0]:
        # A command gets a receipt with what was assumed, a question one reply: never a question back.
        shown, answer = quiet_reply(text, space)
    else:
        answer = ["You said: " + text + ".", "This is the fake tower, so nothing really happened.", "Web is still on the checkout page.", "Api is waiting for your answer."]
    # While it speaks, what it says is the state's `said`; the answer lands on the thread after.
    speak(answer)
    out = {"at": now(), "kind": "answer", "text": shown or " ".join(answer)}
    if space:
        out["space"] = space
    add_history(out)
    set_state(work=None)


def multipart(body, ctype):
    """The text field and file parts of a multipart body: (text, [(filename, bytes)])."""
    boundary = ctype.split("boundary=")[-1].strip('"').encode()
    text, files = "", []
    for part in body.split(b"--" + boundary):
        head, _, data = part.partition(b"\r\n\r\n")
        data = data.rsplit(b"\r\n", 1)[0]
        h = head.decode("utf-8", "replace")
        if 'name="text"' in h and "filename=" not in h:
            text = data.decode("utf-8", "replace")
        elif "filename=" in h:
            files.append((h.split('filename="')[1].split('"')[0], data))
    return text, files


# Questions (docs/questions.md in herder-tower): sets that blocked sessions ask, recommendations, the 90/10 decision.
QUESTIONS = {}
Q_WHO = [("t3", "api"), ("t5", "web")]  # who asks the sets of questions_life
QPOLICY = ["normal"]


def q_publish(op, qs):
    STATE["questions"] = [x for x in QUESTIONS.values()]
    STATE["question_policy"] = QPOLICY[0]
    publish("question", {"op": op, "id": qs["id"], "question": qs if op != "closed" else None})
    if QUIET[0]:
        d_changed()  # an escalated set is a decision in the queue


def q_open(qs):
    QUESTIONS[qs["id"]] = qs
    q_publish("open", qs)


def q_update(qid, **kw):
    qs = QUESTIONS.get(qid)
    if qs:
        qs.update(kw)
        q_publish("update", qs)


def q_close(qid):
    qs = QUESTIONS.pop(qid, None)
    if qs:
        q_publish("closed", qs)


def opt(label, description=""):
    return {"label": label, "description": description, "key": ""}


def questions_life():
    """An escalated three-question set whose recommendations take a few seconds, a permission prompt, and a
    routine question the tower answers by itself (a quiet 'answered' line in the chat)."""
    (a_addr, a_name), (b_addr, b_name) = Q_WHO
    q1 = {"id": "q3f1a9c", "session": a_addr, "name": a_name, "kind": "claude-ask", "title": "3 questions: Database, Features, Deploy",
          "detail": "", "context": "Set up the orders service",
          "tabs": [
              {"title": "Database", "question": "Which database should the orders service use?", "options": [opt("Postgres", "the shared cluster, with the other services"), opt("SQLite", "one file next to the service"), opt("DynamoDB", "managed, pay per request")], "multi": False, "allows_other": True, "answered": False},
              {"title": "Features", "question": "Which features should the first version have?", "options": [opt("Refunds"), opt("Partial shipments"), opt("Invoices as PDF"), opt("Webhooks")], "multi": True, "allows_other": True, "answered": False},
              {"title": "Deploy", "question": "Should I deploy it to production once the tests pass?", "options": [opt("Yes, deploy"), opt("Staging only"), opt("Don't deploy yet")], "multi": False, "allows_other": True, "answered": False}],
          "current_tab": 0, "submit_state": "answering", "recommendations": None, "decision": "escalate",
          "reason": "deploying to production is yours to decide", "status": "open", "error": None, "answered_with": None, "at_ms": now() - 60_000}
    q2 = {"id": "q7c20e1", "session": b_addr, "name": b_name, "kind": "claude-permission", "title": "Run a command",
          "detail": "rm -rf build/ && npm run build:prod", "context": "Fix the checkout page",
          "tabs": [{"title": "", "question": "Do you want to proceed?", "options": [opt("Yes"), opt("Yes, and don't ask again for rm in this project"), opt("No, and tell Claude what to do differently")], "multi": False, "allows_other": False, "answered": False}],
          "current_tab": 0, "submit_state": "single", "recommendations": [{"tab": 0, "options": [
              {"label": "No", "why": "it deletes the build folder; ask first what it needs", "choice": 2},
              {"label": "Yes", "why": "the build folder is generated anyway", "choice": 0},
              {"label": "Yes, don't ask again", "why": "if it keeps rebuilding", "choice": 1}]}],
          "decision": "escalate", "reason": "deleting files", "status": "open", "error": None, "answered_with": None, "at_ms": now() - 20_000}
    q_open(q1)
    q_open(q2)
    while not SUBS:  # the rest happens once a phone watches
        time.sleep(0.5)
    time.sleep(6)
    q_update("q3f1a9c", recommendations=[
        {"tab": 0, "options": [{"label": "Postgres", "why": "the other services already use it", "choice": 0},
                               {"label": "SQLite", "why": "simplest, if it stays small", "choice": 1},
                               {"label": "Postgres, own schema", "why": "shared cluster, kept apart", "choice": {"other": "Postgres, in its own schema"}}]},
        {"tab": 1, "options": [{"label": "Refunds and webhooks", "why": "what the shop asks for most", "choice": {"options": [0, 3]}},
                               {"label": "Refunds only", "why": "smallest first version", "choice": {"options": [0]}},
                               {"label": "All four", "why": "if there's time", "choice": {"options": [0, 1, 2, 3]}}]},
        {"tab": 2, "options": [{"label": "Staging only", "why": "production is yours to decide", "choice": 1},
                               {"label": "Don't deploy yet", "why": "nothing to show yet", "choice": 2},
                               {"label": "Yes, deploy", "why": "if the tests are green", "choice": 0}]}])
    time.sleep(8)
    q3 = {"id": "q90bb12", "session": "t1", "name": "docs", "kind": "claude-ask", "title": "Which test runner?", "detail": "", "context": "Add tests to the docs site",
          "tabs": [{"title": "Runner", "question": "Which test runner should I use?", "options": [opt("Vitest"), opt("Jest")], "multi": False, "allows_other": True, "answered": False}],
          "current_tab": 0, "submit_state": "single", "recommendations": None, "decision": None, "reason": None, "status": "open", "error": None, "answered_with": None, "at_ms": now()}
    q_open(q3)
    time.sleep(2)
    q_update("q90bb12", recommendations=[{"tab": 0, "options": [{"label": "Vitest", "why": "the project already uses Vite", "choice": 0}]}],
             decision="auto", reason="routine: which of two reasonable tools", status="answering")
    time.sleep(1.5)
    q_close("q90bb12")
    add_history({"at": now(), "kind": "answered", "session": "t1", "name": "docs", "text": "answered for you: Which test runner should I use? -> Vitest, because the project already uses Vite"})
    time.sleep(int(os.environ.get("FAKE_TEXT_QUESTION_S", "20")))
    # A session finished its turn with a question in plain text; the tower leaves it to the user.
    q_open({"id": "qtx51d0", "session": b_addr, "name": b_name, "kind": "text", "title": "Open the PR now?", "detail": "", "context": "Fix the checkout page",
            "tabs": [{"title": "", "question": "The checkout fix is done and tested. Want me to open the PR now, or wait for the design review?", "options": [], "multi": False, "allows_other": True, "answered": False}],
            "current_tab": 0, "submit_state": "single", "recommendations": [{"tab": 0, "options": [
                {"label": "Wait for the design review", "why": "the design team asked to see it first", "choice": {"other": "Wait for the design review, then open the PR."}},
                {"label": "Open it as a draft", "why": "reviewers can look early", "choice": {"other": "Open it as a draft PR now."}},
                {"label": "Open the PR now", "why": "it's tested", "choice": {"other": "Yes, open the PR now."}}]}],
            "decision": "escalate", "reason": "pushing to a shared branch", "status": "open", "error": None, "answered_with": None, "at_ms": now()})


def interpret(qs, tab, text):
    t = (text or "").lower().strip(" .!?")
    options = qs["tabs"][tab]["options"]
    words = {"first": 0, "one": 0, "1": 0, "erste": 0, "second": 1, "two": 1, "2": 1, "zweite": 1, "third": 2, "three": 2, "3": 2, "dritte": 2}
    picked = sorted({i for w, i in words.items() if re.search(rf"\b{w}\b", t) and i < len(options)})
    if "last" in t:
        picked = [len(options) - 1]
    picked += [i for i, o in enumerate(options) if o["label"].lower() in t and i not in picked]
    if picked:
        return {"options": picked[: (len(options) if qs["tabs"][tab]["multi"] else 1)], "other": None}
    return {"options": [], "other": text}


def questions_route(h, method, seg, q, b):
    """The question endpoints; True when handled."""
    if seg == ["questions-policy"]:
        if method == "PUT":
            p = json.loads(b or b"{}").get("policy")
            if p not in ("normal", "keep-moving", "ask-everything"):
                h.err(400, "bad_policy", "normal, keep-moving or ask-everything")
                return True
            QPOLICY[0] = p
            set_state(question_policy=p)
        h.send(200, {"policy": QPOLICY[0]})
        return True
    if not seg or seg[0] != "questions":
        return False
    if seg == ["questions"] and method == "GET":
        h.send(200, {"questions": list(QUESTIONS.values())})
        return True
    qs = QUESTIONS.get(seg[1]) if len(seg) > 1 else None
    if qs is None:
        h.err(404, "no_question", "no such question")
        return True
    if len(seg) == 2 and method == "GET":
        h.send(200, qs)
        return True
    if len(seg) == 2 and method == "DELETE":
        q_close(qs["id"])
        h.send(200, {"ok": True})
        return True
    if seg[2:] == ["answer"] and method == "POST":
        ctype = h.headers.get("Content-Type", "")
        files = []
        if ctype.startswith("multipart/"):
            boundary = ctype.split("boundary=")[-1].strip('"').encode()
            body = {}
            for part in b.split(b"--" + boundary):
                head, _, data = part.partition(b"\r\n\r\n")
                data = data.rsplit(b"\r\n", 1)[0]
                hd = head.decode("utf-8", "replace")
                if 'name="json"' in hd:
                    body = json.loads(data)
                elif 'name="tab' in hd:
                    files.append(hd.split('name="')[1].split('"')[0])
        else:
            body = json.loads(b or b"{}")
        answers = body.get("answers", [])
        if FAIL_NEXT[0]:
            FAIL_NEXT[0] = False
            q_update(qs["id"], status="failed", error="the dialog moved to another question")
            h.err(409, "changed", "the dialog moved to another question before the answer went in")
            return True
        print(f"answer {qs['id']}: {json.dumps(answers)} files={files}", flush=True)
        q_update(qs["id"], status="answering", answered_with=answers)

        def finish():
            time.sleep(2)
            q_update(qs["id"], status="answered")
            time.sleep(0.5)
            q_close(qs["id"])
        threading.Thread(target=finish, daemon=True).start()
        h.send(200, {"ok": True, "id": qs["id"], "submitted": True})
        return True
    if seg[2:] == ["interpret"] and method == "POST":
        d = json.loads(b or b"{}")
        tab = int(d.get("tab", 0))
        h.send(200, {"tab": tab, "choice": interpret(qs, tab, d.get("text", ""))})
        return True
    if seg[2:] == ["voice"] and method == "POST":
        tab = int(q.get("tab", 0))
        heard = whisper(b) or "the second one"
        h.send(200, {"tab": tab, "heard": heard, "choice": interpret(qs, tab, heard)})
        return True
    h.err(404, "not_found", "no such path")
    return True


LONG_BODY = """## What changes

A shop that has **Express** switched on shows it as a third delivery choice in
the checkout, next to Standard and Pickup. Its price comes from the shop's own
`express_price` setting, and the order keeps which choice was made.

## Before and after

| | Standard | Pickup | Express |
|---|---|---|---|
| Shown in the checkout | yes | yes | only where the shop has it |
| Price | by weight | free | the shop's `express_price` |
| Order e-mail | unchanged | unchanged | names the choice |

## How it was checked

- [x] Unit tests for the price (14 new, all pass)
- [x] Opened the checkout in three shops:
  - one without Express: nothing new is shown
  - one with Express and no price: the choice is greyed out, with
    "Ask the shop" under it
- [ ] The e-mail in German (needs the translation from EX-41)

### Risk

1. A migration adds two empty columns to `orders`; it changes no existing rows.
2. The order export has one more column at the end, see
   [the export's page](https://example.com/docs/export).

```
npm run test -- checkout
```
"""
LONG_QUESTION = ("May the backend session open the release PR from dev into main now, carrying #407 (the cache switch, off until each step is "
                 "approved) plus two analytics changes with one database migration, leaving the merge to you?")
LONG_MESSAGE = """The release is ready to go. Dev has three changes that production doesn't have yet:

- **#407:** the new cache, behind a switch from this ticket. It stays off until you approve each step.
- **#405 and #406:** two analytics changes by Robin, on dev since this morning.
- **One database migration, from #406:** it adds four empty columns to the `subscriptions` table and changes no existing data.

| Step | What turns on | Who sees it |
|---|---|---|
| 1 | the cache for `GET /plans` | nobody, it only warms up |
| 2 | reads from the cache | 10% of shops |
| 3 | all reads | everyone |

Merging the release PR deploys production at once, so the merge is yours. After that deploy, I'll ask you about the first cache step.

May I open the release PR from dev into main now? It would contain #407 and also Robin's #405 and #406 with one database migration, and I would leave the merge to you."""
# FAKE_FAIL_FIRST_ANSWER=1: the first answer stops with 409 changed (to see the failed state).
FAIL_NEXT = [bool(os.environ.get("FAKE_FAIL_FIRST_ANSWER"))]


# Behaviors (docs/behaviors.md in herder-tower): the rules the tower follows, changed from a screen or by the brain.
BCATS = ["Talking", "Sessions", "Spaces and focus", "Accounts", "Releases and safety", "Questions 90/10", "Screenshots", "Browsers", "Misc"]
BCORE = {"title": "The tower's core", "read_only": True, "text": "You are the tower: the voice and hands of the user's terminal sessions.\nMessages reach you as [voice] (the user), [watch] (a session finished), [question] (a session asks).\nYour tools: tower ask, tower answer, tower recommend, tower behavior.\nBehaviors below are the user's rules; change them only with tower behavior."}


def _b(id, title, cat, source, summary, text, enabled=True):
    return {"id": id, "title": title, "category": cat, "enabled": enabled, "source": source, "summary": summary,
            "created_ms": T0 - 30 * 86400_000, "updated_ms": T0 - 2 * 86400_000, "text": text}


BEHAVIORS = {b["id"]: b for b in [
    _b("heard-not-read", "You are heard, not read", "Talking", "builtin", "Answers are spoken, so they are short and plain",
       "Everything you say is spoken aloud.\nKeep answers to one or two sentences.\nNo lists, no markdown, no code unless asked."),
    _b("be-brief", "Be brief", "Talking", "learned", "One sentence when one will do", "Say the result first, then stop.\nDon't repeat the question back."),
    _b("leave-sessions-running", "Leave sessions running", "Sessions", "builtin", "Never stop or close a session that's working",
       "Don't stop, restart or close a session that is working.\nAsk the user first if a session seems stuck."),
    _b("look-then-hand-off", "Look before you act, then hand off", "Sessions", "builtin", "Read a session's screen before sending it work",
       "Before sending work to a session, read its screen.\nThen hand the work off in one clear message."),
    _b("focus-holds-news", "Focus holds other news", "Spaces and focus", "builtin", "While a space is in focus, news from others waits",
       "When a space is in focus, only its news is spoken.\nOther spaces' news is held until focus clears."),
    _b("browser-per-account", "The browser per account", "Browsers", "learned", "Each Claude account opens links in its own browser",
       "Open links for orca sessions in Brave.\nOpen links for main sessions in Chrome."),
    _b("release-dev-then-prod", "Release dev then prod", "Releases and safety", "learned", "Releases always go to dev first, then dev to prod",
       "Always release via dev first (PR merged into dev), then promote dev to prod.\nNever push straight to prod."),
    _b("questions-90-10", "Questions: answer routine ones", "Questions 90/10", "builtin", "Answer about 90% of questions, leave the rest to the user",
       "Answer routine questions yourself: naming, tests, the safe default.\nLeave deploys, pushes, deleting and money to the user."),
    _b("screenshots-with-replies", "Show screenshots with replies", "Screenshots", "builtin", "When a session sends a screenshot, show it with the answer",
       "When you talk about a session that sent screenshots, add [shot:<id>] to your reply."),
    _b("dev-ports", "Dev ports 3000-3050", "Misc", "user", "Dev servers use ports 3000 to 3050", "Start dev servers on a free port between 3000 and 3050.", enabled=False),
]}
BHIST = []  # {at, op, id, title, by, undid, before, after}


def bdiff(before, after):
    import difflib
    a, b = (before or "").splitlines(), (after or "").splitlines()
    out = []
    for tag, i1, i2, j1, j2 in difflib.SequenceMatcher(None, a, b).get_opcodes():
        if tag == "equal":
            out += ["  " + l for l in a[i1:i2]]
        else:
            out += ["- " + l for l in a[i1:i2]] + ["+ " + l for l in b[j1:j2]]
    return "\n".join(out)


def bview(c):
    return {"at": c["at"], "op": c["op"], "id": c["id"], "title": c["title"], "by": c["by"], "undid": c.get("undid"),
            "diff": bdiff((c["before"] or {}).get("text", ""), (c["after"] or {}).get("text", ""))}


def bchange(op, id, before, after, by, undid=None):
    title = (after or before or {}).get("title", id)
    if after is None:
        BEHAVIORS.pop(id, None)
    else:
        BEHAVIORS[id] = after
    c = {"at": now(), "op": op, "id": id, "title": title, "by": by, "undid": undid, "before": before, "after": after}
    BHIST.append(c)
    v = bview(c)
    set_state(behaviors=bsummary())
    publish("behaviors", v)
    verb = {"add": "Added", "edit": "Changed", "enable": "Turned on", "disable": "Turned off", "remove": "Removed", "undo": "Undid the last change to"}.get(op, op)
    add_history({"at": now(), "kind": "behavior", "text": f"{verb} a behavior: {title}", "diff": v["diff"]})
    return v


def bsummary():
    by = {}
    for b in BEHAVIORS.values():
        by[b["category"]] = by.get(b["category"], 0) + 1
    return {"count": len(BEHAVIORS), "enabled": sum(1 for b in BEHAVIORS.values() if b["enabled"]), "by_category": by, "updated_ms": max([c["at"] for c in BHIST] or [T0])}


def slug(title):
    base = re.sub(r"[^a-z0-9]+", "-", title.lower()).strip("-")[:40] or "behavior"
    id, k = base, 2
    while id in BEHAVIORS:
        id, k = f"{base}-{k}", k + 1
    return id


def behaviors_route(h, method, seg, q, b):
    if seg == ["behaviors"] and method == "GET":
        h.send(200, {"categories": BCATS, "behaviors": sorted(BEHAVIORS.values(), key=lambda x: (BCATS.index(x["category"]) if x["category"] in BCATS else 99, x["title"])),
                     "core": BCORE, "summary": bsummary()})
        return True
    if seg == ["behaviors"] and method == "POST":
        d = json.loads(b or b"{}")
        if not d.get("title") or not d.get("text"):
            h.err(400, "behavior", "a behavior needs a title and its text")
            return True
        nb = {"id": slug(d["title"]), "title": d["title"], "category": d.get("category") if d.get("category") in BCATS else "Misc", "enabled": True,
              "source": "user", "summary": d.get("summary", ""), "created_ms": now(), "updated_ms": now(), "text": d["text"]}
        v = bchange("add", nb["id"], None, nb, "user")
        h.send(201, {"behavior": nb, "change": v})
        return True
    if seg == ["behaviors", "history"]:
        lim = int(q.get("limit", 50))
        h.send(200, {"changes": [bview(c) for c in reversed(BHIST)][:lim]})
        return True
    if seg == ["behaviors", "undo"] and method == "POST":
        last = next((c for c in reversed(BHIST) if c["op"] != "undo" and not c.get("undone")), None)
        if not last:
            h.err(400, "behavior", "nothing to undo")
            return True
        last["undone"] = True
        v = bchange("undo", last["id"], last["after"], last["before"], "user", undid=last["at"])
        h.send(200, {"behavior": last["before"], "change": v})
        return True
    if len(seg) >= 2 and seg[0] == "behaviors":
        cur = BEHAVIORS.get(seg[1])
        if cur is None:
            h.err(404, "behavior", "no behavior " + seg[1])
            return True
        if len(seg) == 2 and method == "GET":
            h.send(200, cur)
            return True
        if seg[2:] == ["preview"] and method == "POST":
            h.send(200, {"id": cur["id"], "diff": bdiff(cur["text"], json.loads(b or b"{}").get("text", cur["text"]))})
            return True
        if len(seg) == 2 and method == "PUT":
            d = json.loads(b or b"{}")
            nb = dict(cur)
            for k in ("title", "category", "summary", "text", "enabled"):
                if k in d:
                    nb[k] = d[k]
            nb["updated_ms"] = now()
            op = ("enable" if d["enabled"] else "disable") if set(d) == {"enabled"} else "edit"
            v = bchange(op, cur["id"], cur, nb, "user")
            h.send(200, {"behavior": nb, "change": v})
            return True
        if len(seg) == 2 and method == "DELETE":
            v = bchange("remove", cur["id"], cur, None, "user")
            h.send(200, {"change": v})
            return True
    h.err(404, "not_found", "no such path")
    return True


def brain_behavior(text):
    """The brain turning 'add a behavior: …' / 'turn off …' into a change; its one-line answer, or None."""
    t = text.strip()
    low = t.lower()
    m = re.match(r"(?:add a behaviou?r|from now on|always|never)[:,]?\s*(.+)", t, re.I)
    if m:
        rule = m.group(1).strip().rstrip(".") + "."
        title = rule.split(",")[0].split(".")[0][:48].strip().capitalize()
        nb = {"id": slug(title), "title": title, "category": "Misc", "enabled": True, "source": "learned", "summary": rule,
              "created_ms": now(), "updated_ms": now(), "text": rule}
        bchange("add", nb["id"], None, nb, "brain")
        return "Added to your behaviors."
    m = re.match(r"turn off (?:the )?(.+?)(?: behaviou?r)?\.?$", low)
    if m:
        hit = next((b for b in BEHAVIORS.values() if m.group(1) in b["title"].lower()), None)
        if hit and hit["enabled"]:
            bchange("disable", hit["id"], hit, dict(hit, enabled=False, updated_ms=now()), "brain")
            return f"Turned off {hit['title']}."
    return None



# --- Quiet Tower (herder-tower docs/quiet-tower.md, "Step 11: the phone") ---
# The queue of decisions, spaces as missions, the thread between sessions, setups, launch and the tell level.
# The data is the design's own example (docs/quiet-tower.html). `--legacy` turns all of it off: every new call
# answers 404 and the state has no `decisions`, as a tower from before does, so the app's fallback can be tried.

QUIET = [True]
TELL = ["decisions"]
VOICE = ["replies"]
ACTS = {}            # id -> act: what the tower opened for a command, with what it assumed
ACT_LINE = {}        # act id -> its chat message's history index
ANSWERS = {}         # how answers go: "wait_ms" before each, "refuse" with these words
DECISIONS = {}       # id -> decision as kept (the queue is made from these and the escalated question sets)
MISSIONS = []
QUIET_NAMES = ["B2C support", "eyz-mediaroom-serverless", "b2c", "b2c-tickets", "B2B ticketing", "eyzflow", "uiux"]
CLOSED_TODAY = []
THREADS = {}
ACTIONS = {}         # id -> a launch or a close a phone started

# The bug spaces' line (herder-tower PR #19, docs/mobile-api.md "Bugs waiting for a space"): bug spaces open a few at a
# time, the rest wait in line, first first. FAKE_FINDINGS: line (default; full, three waiting, one whose space failed to
# open three times), room (one may open: under the cap), none (a tower without the line: no `findings`, its routes 404).
FINDINGS_MODE = os.environ.get("FAKE_FINDINGS", "line")
FINDINGS_ROOM = {"cap": 4, "at_work": 3 if FINDINGS_MODE == "room" else 5}
FINDINGS = [  # in line, first first; all invented
    {"id": "f12", "title": "The total ignores a voucher added after the address", "space": "sandbox", "session": "s1", "session_name": "eyzflow",
     "url": "https://claude.ai/code/artifact/00000000-0000-4000-8000-0000000000f12", "queued_at": T0 - 14 * MIN, "again": 2, "error": "", "tries": 0},
    {"id": "f14", "title": "Search drops the last letter typed on a slow phone", "space": "isa", "session": "s4", "session_name": "isa",
     "url": "https://claude.ai/code/artifact/00000000-0000-4000-8000-0000000000f14", "queued_at": T0 - 125 * MIN, "again": 0,
     "error": "its space didn't open: no session started in it", "tries": 3},
    {"id": "f15", "title": "The tour's last clip plays twice", "space": "isa", "session": "s5", "session_name": "mediaroom",
     "url": "", "queued_at": T0 - 3 * MIN, "again": 0, "error": "", "tries": 0},
]
FINDINGS_DROPPED = {}  # id -> the finding, out of the line (only First brings it back)
FINDINGS_PAUSED = [os.environ.get("FAKE_FINDINGS_PAUSED") == "1"]  # the user paused the line (POST /v1/findings/queue/pause|play)


def findings_line():
    """As `findings::line_view` writes it: the room, and each finding waiting, numbered."""
    n, cap = FINDINGS_ROOM["at_work"], FINDINGS_ROOM["cap"]
    queued = [dict(f, place=i + 1, repo="/src/" + f["session_name"], places=[], writeup=f"/state/findings/{f['id']}.md", follows="", stuck=f["tries"] >= 3)
              for i, f in enumerate(FINDINGS)]
    room = f"{n} bug spaces at work, at most {cap} at once" if cap and n >= cap else None
    paused = FINDINGS_PAUSED[0]
    return {"cap": cap, "session_cap": 0, "sessions": None, "at_work": n, "spaces": [f"bug-{i}" for i in range(n)],
            "full": "the bug queue is paused" if paused else room, "paused": paused, "paused_at": T0 if paused else 0,
            "room_full": room, "queued": queued}


def findings_route(h, method, seg):
    """GET /v1/findings/queue, POST /v1/findings/<id>/bump|drop and /v1/findings/queue/pause|play; True when handled."""
    if FINDINGS_MODE == "none":
        return False
    if seg == ["findings", "queue"] and method == "GET":
        h.send(200, findings_line())
        return True
    if len(seg) == 3 and seg[:2] == ["findings", "queue"] and seg[2] in ("pause", "play") and method == "POST":
        on = seg[2] == "pause"
        changed = FINDINGS_PAUSED[0] != on
        FINDINGS_PAUSED[0] = on
        print(f"bug queue: {seg[2]}", flush=True)
        h.send(200, {"paused": on, "changed": changed, "line": findings_line()})
        publish("missions", missions())
        return True
    if len(seg) == 3 and seg[0] == "findings" and seg[2] in ("bump", "drop") and method == "POST":
        fid, how = seg[1], seg[2]
        if not re.fullmatch(r"f\d+", fid):
            h.err(400, "bad_finding", "a finding looks like f12")
            return True
        f = next((f for f in FINDINGS if f["id"] == fid), None)
        if f is None and how == "bump" and fid in FINDINGS_DROPPED:
            f = FINDINGS_DROPPED.pop(fid)
            FINDINGS.append(f)
        if f is None:
            h.err(404, "no_finding", f"no finding {fid}") if fid not in FINDINGS_DROPPED else h.err(409, "not_in_line", f"{fid} isn't in line: it was dropped")
            return True
        FINDINGS.remove(f)
        if how == "bump":
            FINDINGS.insert(0, dict(f, tries=0, error=""))
        else:
            FINDINGS_DROPPED[fid] = f
        print(f"finding {fid}: {how}", flush=True)
        h.send(200, {"id": fid, "state": "queued" if how == "bump" else "dropped", "line": findings_line()})
        publish("missions", missions())
        return True
    return False
CLOSED_DECISIONS = []
MODEL = {"program": "claude", "model": "claude-opus-5-5", "effort": "high",
         "choices": {"models": [{"id": "claude-fable-5-2", "label": "Fable 5.2"}, {"id": "claude-opus-5-5", "label": "Opus 5.5"},
                                {"id": "claude-sonnet-5-5", "label": "Sonnet 5.5"}, {"id": "claude-haiku-5-5", "label": "Haiku 5.5"}],
                     "efforts": ["low", "medium", "high", "xhigh", "max"]},
         "running": [{"brain": "tower", "space": None, "address": "t1", "model": "claude-opus-5-5", "effort": "high", "restart": False}],
         "restart_needed": False, "locked_by_args": False, "locked": {"model": None, "effort": None}}
SETUPS = [
    {"name": "eyzflow + mediaroom on orca", "account": "orca", "repos": ["~/Work/eyz/eyzflow", "~/Work/eyz/eyz-mediaroom-serverless"]},
    {"name": "landing page on orca", "account": "orca", "repos": ["~/Work/eyz/industrial-landing-page"]},
    {"name": "herder-tower on default", "account": "default", "repos": ["~/Work/herder-tower"]},
]
PORT = [3018]


def _ms(address, name, status, account, worktree, port, said):
    branch = "/".join(reversed(worktree.split("@", 1))) if worktree and "@" in worktree else None
    return {"address": address, "name": name, "status": status, "account": account, "worktree": worktree, "branch": branch, "port": port, "said": said}


def model_says():
    label = lambda m: next((c["label"] for c in MODEL["choices"]["models"] if c["id"] == m), m)
    run = MODEL["running"][0]
    says = f"The tower's brain runs on {label(run['model'])} at {run['effort']} effort."
    if MODEL["restart_needed"]:
        says += f" {label(MODEL['model'])} at {MODEL['effort']} effort applies when it restarts."
    return dict(MODEL, says=says)


def fake_plan(kind):
    """The plan that is open, as the tower's state carries it (Plan::view): ready with a migration PR and a UI PR, writing, blocked, failed or none."""
    if kind == "none":
        return None
    draft = {"space": "live-editor", "goal": "Edit storefront pages live, with a preview beside them",
             "done_when": "an editor changes a page in the preview and publishes it",
             "sessions": [{"repo": "eyzflow", "why": "the drafts table and its API"}, {"repo": "eyzflow-admin-dashboard", "why": "the live editor"}]}
    prs = [
        {"n": 1, "repo": "eyzflow", "base": "dev", "title": "Drafts for live edits",
         "changes": "Adds a storefront_drafts table and the API to save, preview and publish a draft.",
         "files": ["db/migrations/0042_storefront_drafts.sql", "src/drafts/api.ts", "src/drafts/store.ts", "src/drafts/publish.ts", "test/drafts.test.ts"],
         "migration": True, "breaking": "", "escalate": [], "after": [],
         "checks": [check(1, "The migration creates storefront_drafts and rolls back cleanly", "npm run db:migrate, then npm run db:rollback, on a scratch database", "the migrate and rollback output"),
                    check(2, "The API saves, previews and publishes one draft per page", "add src/drafts/api.test.ts and run npm test -- drafts", "test output"),
                    check(3, "On dev, publishing a draft changes the live page", "after the deploy to dev, publish one draft and load the page", "the response and the page, in a log")],
         "edge_cases": [{"case": "A page that already has a draft: no second row", "checks": ["c2"]},
                        {"case": "Publishing a draft someone changed meanwhile", "checks": ["c2", "c3"]},
                        {"case": "Rolling back after drafts exist", "checks": ["c1"]}],
         "score": {"needs_review": True, "line": "Needs review: a database migration (db/migrations/0042_storefront_drafts.sql)",
                   "reasons": ["a database migration (db/migrations/0042_storefront_drafts.sql)"], "flags": ["migration"], "planned": "p3#1"}},
        {"n": 2, "repo": "eyzflow-admin-dashboard", "base": "dev", "title": "The live editor with its preview",
         "changes": "A side panel to edit a page's blocks, with the page's preview beside it.",
         "files": ["src/editor/LivePanel.tsx", "src/editor/Preview.tsx", "src/editor/blocks.ts"],
         "migration": False, "breaking": "", "escalate": [], "after": [1],
         "checks": [check(1, "Each block edits in the panel and shows in the preview", "add src/editor/LivePanel.test.tsx and run npm test -- LivePanel", "test output"),
                    check(2, "On dev, an editor changes a heading and sees it live", "open a page in the editor on dev and change its heading", "two screenshots: before and after")],
         "edge_cases": [{"case": "A block type the editor doesn't know shows read-only", "checks": ["c1"]},
                        {"case": "The preview of a page with no blocks", "checks": ["c1", "c2"]}],
         "score": {"needs_review": False, "line": "Low risk: no migration, breaking change, secrets, infrastructure or auth",
                   "reasons": [], "flags": [], "planned": "p3#2"}},
    ]
    # Who outside depends on each (feature impact): PR 1 breaks a reader of its API, PR 2 has a user it doesn't break, PR 3 none.
    breaking = {"what": "the response field page.body (now page.blocks)", "used_by": "storefront-web src/pages/render.ts renderPage", "breaks": True}
    prs[0].update(dependents=[breaking], outside="rg over ~/Work for page.body and storefront_drafts")
    why = f"a breaking change ({breaking['what']}, used by {breaking['used_by']})"
    sc = prs[0]["score"]
    sc.update(reasons=sc["reasons"] + [why], flags=sc["flags"] + ["breaking"], line="Needs review: " + "; ".join(sc["reasons"] + [why]))
    prs[1].update(dependents=[{"what": "the LivePanel component", "used_by": "eyzflow-admin-dashboard src/pages/Settings.tsx SettingsPage", "breaks": False}],
                  outside="rg over ~/Work for LivePanel: one use, its props unchanged")
    prs.append({"n": 3, "repo": "eyzflow", "base": "dev", "title": "Purge the CDN when a draft is published",
                "changes": "A webhook that purges the page's CDN cache after a publish.",
                "files": ["src/drafts/purge.ts", "test/purge.test.ts"], "migration": False, "breaking": "", "escalate": [], "after": [1],
                "checks": [check(1, "Publishing a draft purges that page's cache", "add test/purge.test.ts and run npm test -- purge", "test output")],
                "edge_cases": [{"case": "A publish while the CDN is down: retried, not lost", "checks": ["c1"]}],
                "dependents": [], "outside": "rg over ~/Work for purgePage and /v1/drafts/purge: nothing outside eyzflow uses them",
                "score": {"needs_review": False, "line": "Low risk: no migration, breaking change, secrets, infrastructure or auth", "reasons": [], "flags": [], "planned": "p3#3"}})
    p = {"id": "p3", "form": "page", "status": "ready", "ticket": "SHOP-212 Storefront live editor\nEditors change a page and see it live before publishing.",
         "draft": draft, "revision": 1, "address": "t40", "planner": "idle", "blocked": False, "answering": False,
         "dir": "/tower/plans/p3", "plan_md": "/tower/plans/p3/plan.md", "url": "https://claude.ai/artifact/00000000-0000-4000-8000-000000000003", "why": "",
         "thread": [{"from": "user", "text": "Keep the migration in its own PR.", "at": T0 - 20 * MIN},
                    {"from": "planner", "text": "Done: PR 1 is the migration and its API, PR 2 the editor.", "at": T0 - 18 * MIN}],
         "created_ms": T0 - 40 * MIN, "ready_ms": T0 - 22 * MIN, "updated_ms": T0 - 18 * MIN, "closed_ms": None, "launched": None, "prs": prs}
    if kind == "writing":
        p.update(status="writing", planner="working", url=None, ready_ms=None, revision=0, prs=[], thread=[], updated_ms=T0 - 2 * MIN)
    elif kind == "blocked":
        p.update(status="writing", planner="blocked", blocked=True, url=None, ready_ms=None, revision=0, prs=[], thread=[], updated_ms=T0 - 1 * MIN)
    elif kind == "failed":
        p.update(status="failed", planner="gone", address=None, url=None, ready_ms=None, revision=0, prs=[], thread=[],
                 why="the planner ended before it published the plan", updated_ms=T0 - 5 * MIN)
    return p


def quiet_world():
    """Replaces the made-up shop with the design's example: five missions, three decisions, a thread, a record."""
    global SPACES
    MISSIONS[:] = [
        {"name": "sandbox", "goal": "A plan for the storefront live editor", "done_when": "the plan is written and all three sessions agree on it",
         "standing": False, "state": "open", "follow": False, "mute": False, "report": None, "thread_count": 33,
         "sessions": [_ms("s1", "eyzflow", "done", "orca", "eyzflow@sandbox", 3010, "Wrote the plan"),
                      _ms("s2", "mediaroom", "done", "orca", "mediaroom@sandbox", 3011, "Answered the planning questions"),
                      _ms("s3", "project", "done", "orca", "sandbox-project@sandbox", 3012, "Checked the estimate")],
         "requests": [{"id": "a31", "title": "Plan the storefront live editor", "state": "done", "done": 3, "total": 3}],
         "tower": {"name": "tower-sandbox", "status": "ready", "address": "t21"}},
        {"name": "isa", "goal": "Voice clips for the Ingest tour, live", "done_when": "the release is out and the tour plays on production",
         "standing": False, "state": "open", "follow": False, "mute": False, "report": None, "thread_count": 1,
         "sessions": [_ms("s4", "eyzflow", "done", "orca", "eyzflow@isa", 3013, "Uploaded 12 clips to dev and production"),
                      _ms("s5", "mediaroom", "working", "orca", "mediaroom@isa", 3014, "Runs the last step after the two merges")],
         "requests": [{"id": "a32", "title": "Voice clips for the Ingest tour", "state": "working", "done": 5, "total": 6}],
         "tower": {"name": "tower-isa", "status": "working", "address": "t22"}},
        {"name": "industrial-landing-page", "goal": "New product drawings on the landing page", "done_when": "every section has its drawing and the page is live",
         "standing": False, "state": "open", "follow": False, "mute": False, "report": None, "thread_count": 0,
         "sessions": [_ms("s6", "landing", "working", "orca", "industrial-landing-page@landing", 3015, "Reworking the product drawings")],
         "requests": [{"id": "a33", "title": "Rework the product drawings", "state": "working", "done": 0, "total": 1}]},
        {"name": "M5 Pro", "goal": None, "done_when": None, "standing": True, "state": "open", "follow": False, "mute": False, "report": None, "thread_count": 0,
         "sessions": [_ms("s7", "herder-tower · default", "done", "default", "herder-tower@m5-pro-1", None, "Merged the fix and restarted the tower"),
                      _ms("s8", "herder-tower · orca", "working", "orca", "herder-tower@m5-pro-2", None, "Rethinking the Mac tower's UX")],
         "requests": [{"id": "a34", "title": "Rethink the Mac tower's UX", "state": "working", "done": 0, "total": 1}]},
        {"name": "Anna", "goal": "Support pictures on cases, in production", "done_when": "the release is live and the case shows its pictures",
         "standing": False, "state": "ready", "follow": False, "mute": False, "thread_count": 1,
         "report": "Support pictures are live on production. Released at 14:55 UTC, health check passing. Both sessions have finished.",
         "sessions": [_ms("s9", "eyzflow", "done", "orca", "eyzflow@anna", 3016, "Checked the case on production"),
                      _ms("s10", "mediaroom", "done", "orca", "mediaroom@anna", 3017, "Release live since 14:55 UTC")],
         "requests": [{"id": "a35", "title": "Support pictures, released", "state": "done", "done": 2, "total": 2}]},
    ]
    STATE["agents"] = [{"address": x["address"], "name": x["name"], "status": "idle" if x["status"] == "done" else x["status"], "app": "claude-code", "account": x["account"]}
                       for m in MISSIONS for x in m["sessions"]]
    SPACES = [(m["name"], [x["address"] for x in m["sessions"]], m["goal"]) for m in MISSIONS]
    DECISIONS.clear()
    for d in [
        {"id": "d-db", "key": "raised:sandbox:production-read", "kind": "permission", "space": "sandbox", "sessions": ["s1", "s2", "s3"],
         "title": "Allow one read of the production database", "why": "Production data",
         "detail": "psql $PROD_READONLY -c \"select id, status, updated_at from storefront_drafts limit 200\"",
         "options": [{"label": "Allow once", "why": "", "pick": True}, {"label": "No", "why": "", "pick": False}], "prs": [], "first_ms": now() - 2 * MIN, "count": 3,
         # Risk and confidence (feature scoring): high risk always comes to the user.
         "scores": {"risk": "high", "risk_why": "it reads production data", "floor": "high", "floor_why": "a production database",
                    "confidence": 0.9, "confidence_why": "the brain said 0.90", "brain_confidence": 0.9,
                    "decided": "escalate", "decided_why": "high risk always comes to you", "kind": "sandbox|bash:psql", "line": "risk high · confidence 0.90"}},
        # A command the tower told in words (`title`, `summary`): the command itself (`full`) on request.
        {"id": "d-exports", "key": "ask:sandbox:exports", "kind": "permission", "space": "sandbox", "sessions": ["s2"],
         "title": "Delete the shop's exports older than 30 days?", "title_full": "Allow: Clear the old exports?",
         "summary": "Removes old export files from the shop project's exports folder and prints how many went. The files can't be brought back, but the shop can export them again.",
         "detail": "", "full": "cd ~/Work/shop\nnode --input-type=module - <<'EOF'\nimport { readdir, unlink } from \"node:fs/promises\"\n"
                               "const old = (await readdir(\"exports\")).filter((f) => ageInDays(f) > 30)\nfor (const f of old) await unlink(`exports/${f}`)\n"
                               "console.log(\"removed\", old.length)\nEOF",
         "why": "it deletes or overwrites", "options": [{"label": "Yes", "why": "", "pick": True}, {"label": "No", "why": "", "pick": False}], "prs": [], "first_ms": now() - 3 * MIN, "count": 1},
        # The tower's view since 24c1c47: a short title (its first sentence), the rest leading the detail, the whole in title_full;
        # asked again minutes after it was answered (the same id), twice in all; its pick not the first option.
        {"id": "d-roll", "key": "question:sandbox:checkout-rollout", "kind": "choice", "space": "sandbox", "sessions": ["s2"],
         "title": "Roll the new checkout out to 10% of shoppers first, or to everyone at once?",
         "title_full": "Roll the new checkout out to 10% of shoppers first, or to everyone at once? The flag is ready on both apps, the dashboards "
                       "watch conversion and errors per variant, and the last rollout this size took two days to settle.",
         "detail": "The flag is ready on both apps, the dashboards watch conversion and errors per variant, and the last rollout this size took two days to settle."
                   "\n\nflag: checkout_v2 · dashboards: conversion, errors · rollback: one switch",
         "why": "Rollout", "count": 2, "again": {"why": "Asked again: you answered \u201c10% first\u201d", "at_ms": now() - 6 * MIN},
         "options": [{"label": "Everyone at once", "why": "", "pick": False}, {"label": "10% first", "why": "the tower's pick: a smaller blast radius", "pick": True},
                     {"label": "Wait until Monday", "why": "", "pick": False}],
         "prs": [], "first_ms": now() - 3 * MIN},
        # A merge raise the tower holds until its PR's merge card (the merge is asked there): under On hold, no Back to waiting.
        {"id": "d-raise", "key": "raised:isa:merge-845", "kind": "raised", "space": "isa", "sessions": ["s5"],
         "title": "Merge PR #845 into dev once its review passes (example/support)", "why": "merge", "detail": "", "options": [], "prs": [],
         "hold": {"reason": "until its PR's merge card: the merge is asked there", "by": "tower", "since_ms": now() - 2 * MIN, "until_prs": []},
         "first_ms": now() - 2 * MIN},
        # One the user held, for the difference: Back to waiting.
        {"id": "d-later", "key": "raised:industrial-landing-page:launch-post", "kind": "raised", "space": "industrial-landing-page", "sessions": ["s6"],
         "title": "Post the launch note on the blog?", "why": "Content", "detail": "", "options": [], "prs": [],
         "hold": {"reason": "after the launch", "by": "phone:d_demo", "since_ms": now() - 20 * MIN, "until_prs": []},
         "first_ms": now() - 40 * MIN},
        {"id": "d-pick", "key": "question:industrial-landing-page:which-microscope-drawing", "kind": "choice", "space": "industrial-landing-page", "sessions": ["s6"],
         "title": "Which microscope drawing?", "why": "Design choice", "detail": "",
         "options": [{"label": "B, magnified view", "why": "the tower's pick: it reads at small sizes", "pick": True}, {"label": "A", "why": "", "pick": False}, {"label": "C", "why": "", "pick": False}],
         "prs": [], "first_ms": now() - 4 * MIN,
         "scores": {"risk": "low", "risk_why": "a drawing on a page, easy to change back", "floor": "low", "floor_why": "",
                    "confidence": 0.55, "confidence_why": "the brain said 0.70; you chose another than its pick 2 of 4 times for this kind", "brain_confidence": 0.7,
                    "decided": "escalate", "decided_why": "low risk needs confidence 0.60 (it has 0.55)", "kind": "industrial-landing-page|choice:which drawing", "line": "risk low · confidence 0.55"}},
        # The tower's merge card as it is now: only the PRs ready for the user (its drafts wait outside it), each saying
        # what it does; one without a description says so, and its session was asked for one.
        {"id": "d-gaps", "key": "merge:isa:example/support", "kind": "merge", "space": "isa", "sessions": [],
         "title": "Merge PR #839 into dev, then PR #842 into dev (example/support)", "why": "merge", "detail": "", "options": [],
         "prs": [{"repo": "example/support", "number": 839, "base": "dev", "title": "Support Studio: call Unanswered \"Knowledge gaps\"",
                  "body": "## Summary\n\nSupport Studio's **Unanswered** page is now called **Knowledge gaps**: in the studio column, the breadcrumb, the page title "
                          "and the assistant's manifest (en \"Knowledge gaps\", de \"Wissenslücken\", fr \"Lacunes de connaissances\").\n\n"
                          "The route stays `/support/setup/unanswered`, so no redirect is needed.\n\n## Testing\n\n- ran the i18n check and the breadcrumb tests\n"
                          "- opened the page in all three languages",
                  "summary": "Support Studio's Unanswered page is renamed Knowledge gaps everywhere users see it, in English, German and French. "
                             "The web address stays the same, so existing links keep working and there's no migration."},
                 {"repo": "example/support", "number": 842, "base": "dev", "title": "Support Studio: count open knowledge gaps in the column",
                  "body": "", "asked_body": True}],
         "first_ms": now() - 45 * MIN},
        # A description as sessions write them (wrapped lines, a table, a checklist, lists in lists), and a question with
        # its short line, its summary and its session's whole message: what an open card must lay out.
        {"id": "d-long", "key": "merge:isa:example/shop", "kind": "merge", "space": "isa", "sessions": [],
         "title": "Merge PR #318 into dev (example/shop)", "why": "merge", "detail": "", "options": [],
         "prs": [{"repo": "example/shop", "number": 318, "base": "dev", "title": "feat(checkout): a third delivery choice, Express, can be picked and priced where the shop has it",
                  "body": LONG_BODY,
                  "summary": "Shoppers can pick Express delivery, with its price shown, in shops that switched it on. Two new columns are added to the orders table; shops without Express see no change."}],
         "first_ms": now() - 3 * MIN},
        {"id": "d-ask", "key": "question:isa:release-pr", "kind": "question", "space": "isa", "sessions": ["s5"], "why": "it deploys or releases",
         "title": "Open the release PR from dev into main now?", "title_full": LONG_QUESTION,
         "summary": "It carries the cache switch, still off, and two analytics changes by Robin with one database migration. Opening it changes nothing; merging it deploys production at once.",
         "full": LONG_MESSAGE, "detail": LONG_QUESTION + "\n\n…" + LONG_MESSAGE[-500:],
         "options": [{"label": "Yes, open the release PR", "why": "You said go for prod. The migration only adds empty columns, and opening the PR changes nothing until you merge it.", "pick": True},
                     {"label": "Check with Robin first", "why": "Two analytics changes and their migration would go to production with ours.", "pick": False},
                     {"label": "Wait", "why": "Leave production as it is for now.", "pick": False}],
         "prs": [], "first_ms": now() - 2 * MIN,
         "scores": {"risk": "high", "risk_why": "it deploys or releases", "floor": "high", "floor_why": "it deploys or releases", "confidence": 0.7, "confidence_why": "", "brain_confidence": 0.7,
                    "decided": "escalate", "decided_why": "high risk: always yours", "kind": "isa|question:release", "line": "risk high · confidence 0.70"}},
        {"id": "d-planq", "key": "plan:p4:q3", "kind": "choice", "space": "sandbox", "sessions": [], "why": "plan",
         "title": "Publish to MediaRoom at once, or batch every 5 minutes?", "detail": "decides stage 3's webhook",
         "options": [{"label": "At once", "why": "simplest", "pick": True}, {"label": "Batch every 5 minutes", "why": "fewer calls", "pick": False}], "prs": [],
         "first_ms": now() - 12 * MIN},
        {"id": "d-planrev", "key": "plan:p3:rev:3", "kind": "choice", "space": "isa", "sessions": [], "why": "plan",
         "title": "Revise isa's plan: MediaRoom wants signed payloads?",
         "detail": "version 2 → 3. Why: MediaRoom's webhook wants a signed payload (f2).\n- Stage s3 signs its payload with the MediaRoom key\n- A pre-check: the key is on dev",
         "options": [{"label": "Apply it", "why": "", "pick": True}, {"label": "Keep the plan as it is", "why": "", "pick": False}], "prs": [],
         "first_ms": now() - 25 * MIN},
        {"id": "d-pr", "key": "merge:example/mediaroom", "kind": "merge", "space": "isa", "sessions": [],
         "title": "2 pull requests ready to merge", "why": "Merge", "detail": "",
         "options": [],
         "prs": [{"repo": "example/mediaroom", "number": 1273, "base": "dev"}, {"repo": "example/mediaroom", "number": 1277, "base": "main"}],
         "first_ms": now() - 31 * MIN},
    ]:
        DECISIONS[d["id"]] = dict(d, question_id=None, last_ms=d["first_ms"], count=d.get("count", 1), state="open")
    THREADS.clear()
    THREADS["sandbox"] = [
        {"at": T0 - 26 * MIN, "from": "s3", "from_name": "project", "to": "s1", "to_name": "eyzflow", "text": "Four changes to the plan summary."},
        {"at": T0 - 9 * MIN, "from": "s2", "from_name": "mediaroom", "to": "s1", "to_name": "eyzflow", "text": "Answers on stale writes and publish events."},
        {"at": T0 - 6 * MIN, "from": "s2", "from_name": "mediaroom", "to": "s1", "to_name": "eyzflow", "text": "Answer on the read-only key question."},
    ]
    THREADS["isa"] = [{"at": T0 - 50 * MIN, "from": "s5", "from_name": "mediaroom", "to": "s4", "to_name": "eyzflow", "text": "The clips are ready and release #1277 is open."}]
    THREADS["Anna"] = [{"at": T0 - 8 * 60 * MIN, "from": "s9", "from_name": "eyzflow", "to": "s10", "to_name": "mediaroom", "text": "Production check of the case passed."}]
    n = 0
    for sp, msgs in THREADS.items():
        for msg in msgs:
            n += 1
            msg.update(id=f"t{n}", space=sp, delivered=True)
    # The shots and the record of the same day.
    pics = list(SHOT_PICS)
    SHOT_PICS[f"{T0}-quiet-window.png"] = page((90, 110, 160), dark=True)
    SHOT_PICS[f"{T0}-quiet-panel.png"] = page((120, 140, 200), dark=True)
    SHOT_PICS[f"{T0}-anna-case.png"] = page((170, 90, 140))
    shots = [
        (f"{T0}-quiet-window.png", 12, "s8", "herder-tower · orca", "M5 Pro", "Quiet Tower: every state of the orb, the floating panel and the full window"),
        (f"{T0}-quiet-panel.png", 14, "s8", "herder-tower · orca", "M5 Pro", "Quiet Tower: the floating panel above the full window it opens"),
        (pics[0], 95, "s6", "landing", "industrial-landing-page", "The film-frames drawing, variant D2"),
        (pics[1], 120, "s6", "landing", "industrial-landing-page", "The microscope drawing, variant B"),
        (f"{T0}-anna-case.png", 8 * 60, "s9", "eyzflow", "Anna", "A case showing its support pictures on production"),
        (pics[2], 9 * 60, "s4", "eyzflow", "isa", "The Ingest walk on dev with the highlight fixed"),
    ]
    SHOTS[:] = [{"id": i, "at": T0 - m * MIN, "session": a, "name": n, "space": sp, "account": "orca", "job": None, "caption": c,
                 "path": "/tower/attachments/screenshots/" + i, "url": "/v1/screenshots/" + i} for (i, m, a, n, sp, c) in shots]
    STATE["screenshots"] = SHOTS
    STATE["said"] = "The plan for the storefront live editor is finished and checked."
    JOBS[:] = [
        {"job": "j31", "session": "s1", "name": "eyzflow", "space": "sandbox", "account": "orca", "status": "done", "asked": "Plan the storefront live editor", "summary": "Wrote the plan", "started_ms": T0 - 70 * MIN, "updated_ms": T0 - 16 * MIN},
        {"job": "j32", "session": "s5", "name": "mediaroom", "space": "isa", "account": "orca", "status": "working", "asked": "Voice clips for the Ingest tour", "summary": "", "started_ms": T0 - 10 * 60 * MIN, "updated_ms": T0 - 31 * MIN},
        {"job": "j33", "session": "s6", "name": "landing", "space": "industrial-landing-page", "account": "orca", "status": "working", "asked": "Rework the product drawings", "summary": "", "started_ms": T0 - 3 * 60 * MIN, "updated_ms": T0 - 4 * MIN},
    ]
    PRS.clear()
    for pr in [
        # Clean in the list, conflicting once the merge sheet asks GitHub: "Resolve conflicts".
        dict(_pr("example/mediaroom", 1273, "feat: voice clips for the Ingest tour", "dev", "ingest-clips", [("CI / build", True), ("CI / test", True)], "s5", "mediaroom", "isa", 33, waiting=True), conflicts_on_look=True),
        _pr("example/mediaroom", 1277, "release: the Ingest tour with its voice clips", "main", "dev", [("CI / build", True), ("CI / test", True), ("e2e", True)], "s5", "mediaroom", "isa", 31, waiting=True),
        _pr("example/landing", 42, "feat: the microscope drawing, variant B", "dev", "drawing-microscope-b", [("CI / build", True), ("CI / test", True)],
            "s6", "landing", "industrial-landing-page", 40, state="merged", merged_by="tower"),
    ]:
        PRS[f"{pr['repo']}#{pr['number']}"] = pr
    if os.environ.get("FAKE_CI_FIXED_S"):
        # Passing in the list, its e2e fails once the merge sheet asks GitHub (the look is newer), until its session's
        # fix lands (ci_fixed): the sheet asks "Merge anyway" meanwhile.
        next(p for k, p in PRS.items() if k.endswith("#1277"))["fails_on_look"] = True
    # Review scores (feature scores): the release into main needs review, the rest are low risk; the tower merged #42 itself.
    low = {"needs_review": False, "line": "Low risk: no migration, breaking change, secrets, infrastructure or auth", "reasons": [], "flags": []}
    PRS["example/mediaroom#1273"].update(score=dict(low, planned="p3#1", sha=PRS["example/mediaroom#1273"]["head_sha"]))
    PRS["example/mediaroom#1277"].update(score={"needs_review": True, "line": "Needs review: a deploy or release (release: dev into main)",
                                                 "reasons": ["a deploy or release (release: dev into main)"], "flags": ["deploy"], "planned": "p3#2",
                                                 "sha": PRS["example/mediaroom#1277"]["head_sha"]})
    PRS["example/landing#42"].update(score=dict(low, planned="p4#1", sha=PRS["example/landing#42"]["head_sha"]),
                                     auto={"state": "merged", "why": "low risk, into dev; its checks passed and its reviewer agreed", "sha": PRS["example/landing#42"]["head_sha"], "at_ms": T0 - 35 * MIN})
    STATE["auto_merge"] = True
    # The PR of the long card (d-long): every line a merge card can have under it.
    shop = _pr("example/shop", 318, "feat(checkout): a third delivery choice, Express, can be picked and priced where the shop has it", "dev", "feature/checkout-express-delivery-third-choice-and-price",
               [("CI / build", True), ("CI / test", True), ("CI / lint", True)], "s5", "shop", "isa", 3, waiting=True)
    shop["score"] = {"needs_review": True, "line": "Needs review: a database migration (src/migrations/0042-order-delivery-columns.ts); infrastructure (.github/workflows/deploy-update-functions.yml and 2 more); and 1 more",
                     "reasons": ["a database migration"], "flags": ["migration"], "planned": "p3#1", "sha": shop["head_sha"]}
    shop["validation"] = {"checks": [check(1, "Express shows only where the shop has it", "npm test -- checkout", "test output", "passed", "14 passing", mins=20),
                                     check(2, "An Express order keeps its choice", "place an order on dev", "the order's row", "passed", "delivery: express", mins=12),
                                     # A session's own check: named by its words, its evidence with the Mac's paths.
                                     {"id": "Shoppers keep the delivery they picked when they come back", "what": "Shoppers keep the delivery they picked when they come back", "how": "its session's own check",
                                      "evidence": "", "status": "passed", "proof": "31 visits replayed, all kept it: see /private/tmp/shop/out/visits.html and /private/tmp/shop/out/timing.csv", "by": "s5", "at_ms": now() - 9 * MIN}],
                          "edge_cases": []}
    PRS["example/shop#318"] = shop
    # Validation (feature validation): each planned PR's checks as its session reported them.
    PRS["example/mediaroom#1273"]["validation"] = {
        "checks": [check(1, "Each clip plays at its step of the tour", "npm test -- tour-clips", "test output", "passed", "14 passing (tour-clips)", mins=40),
                   check(2, "The clips load from the CDN on dev", "open the Ingest tour on dev and play each step", "a screenshot of each step", "passed",
                         "/tower/attachments/screenshots/ingest-dev-1.png … ingest-dev-6.png", mins=36),
                   check(3, "A missing clip skips its step quietly", "remove one clip on a scratch build and walk the tour", "the console log", "passed",
                         "step 4 skipped, no error in the console", mins=35)],
        "edge_cases": [{"case": "A step without its clip", "checks": ["c3"]}, {"case": "A slow network: the clip loads late", "checks": ["c2"]}]}
    PRS["example/mediaroom#1277"]["validation"] = {
        "checks": [check(1, "The release notes list every clip", "compare the notes with the 12 clips", "the notes", "passed", "notes checked against the 12 clips", mins=33),
                   check(2, "On production, the tour plays its clips after the deploy", "after the deploy, open the Ingest tour on production and play it through",
                         "a screen recording", "not_run", "not reported when its session finished its turn on the PR", by="tower", mins=31),
                   check(3, "The health check stays green during the deploy", "watch /health during a deploy to staging", "the health log", "failed",
                         "2 of 40 health checks timed out at 14:52", mins=32)],
        "edge_cases": [{"case": "A visitor mid-tour during the deploy", "checks": ["c2", "c3"]}, {"case": "Rolling the release back", "checks": ["c1"]}]}
    PRS["example/landing#42"]["validation"] = {
        "checks": [check(1, "The drawing scales from 320 to 1440 px", "npm test -- drawings", "test output", "passed", "8 passing (drawings)", by="s6", mins=45),
                   check(2, "On dev, the section shows variant B", "open the landing page on dev", "a screenshot", "passed",
                         "/tower/attachments/screenshots/landing-dev-b.png", by="s6", mins=42)],
        "edge_cases": [{"case": "A narrow phone: the drawing doesn't overflow", "checks": ["c1"]}]}
    # Release tracks (feature releases): where each space's changes stand, as FAKE_RELEASES says.
    STATE["releases"] = fake_releases(os.environ.get("FAKE_RELEASES", "second"))
    # Breaking changes (feature impact): who outside depends on what each PR changes.
    searched = ["mediaroom", "mediaroom-web", "ingest-app", "eyzflow", "landing", "landing-admin"]
    dep = lambda repo, file, line, uses, within, text: {"repo": repo, "file": file, "line": line, "uses": uses, "within": within, "text": text}
    i1273 = {"repo": "mediaroom",
             "things": [{"kind": "function", "name": "formatClipUrl", "change": "renamed", "renamed_to": "clipUrl", "file": "src/clips/url.ts"},
                        {"kind": "field", "name": "clip_url", "change": "renamed", "renamed_to": "audio_url", "file": "src/api/clips.ts"}],
             "dependents": [dep("mediaroom", "src/tour/preload.ts", 12, "formatClipUrl", "preloadTour", "urls.map(formatClipUrl)"),
                            dep("mediaroom-web", "src/tour/index.ts", 3, "formatClipUrl", "", "import { formatClipUrl } from '@mediaroom/clips'"),
                            dep("mediaroom-web", "src/tour/Step.tsx", 18, "formatClipUrl", "renderStep", "<audio src={formatClipUrl(step.clip)} />"),
                            dep("ingest-app", "lib/tour/player.dart", 77, "clip_url", "playStep", "final url = step['clip_url'] as String;"),
                            dep("ingest-app", "lib/tour/clip.dart", 41, "clip_url", "Clip.fromJson", "url: json['clip_url'] as String,")],
             "searched": searched, "reports": [], "sha": PRS["example/mediaroom#1273"]["head_sha"], "checked_ms": T0 - 30 * MIN}
    i1277 = {"repo": "mediaroom", "things": [], "dependents": [], "searched": searched, "sha": PRS["example/mediaroom#1277"]["head_sha"], "checked_ms": T0 - 29 * MIN,
             "reports": [{"verdict": "breaks", "text": "The Ingest app's tour test fails against this release: tour.spec.ts still expects clip_url (ran npm test in ingest-app)",
                          "by": "t61", "at_ms": T0 - 28 * MIN}]}
    i42 = {"repo": "landing", "things": [{"kind": "type", "name": "DrawingProps", "change": "signature", "file": "src/drawings/types.ts"}],
           "dependents": [], "searched": searched, "sha": PRS["example/landing#42"]["head_sha"], "checked_ms": T0 - 44 * MIN,
           "reports": [{"verdict": "clean", "text": "type-checked landing-admin against it: no errors", "by": "s6", "at_ms": T0 - 43 * MIN}]}
    for k, imp in [("example/mediaroom#1273", i1273), ("example/mediaroom#1277", i1277), ("example/landing#42", i42)]:
        PRS[k]["impact"] = imp
        b = impact_breaking(imp)
        if b:
            reason = "a breaking change (" + "; ".join(b[:2]) + (f"; and {len(b) - 2} more" if len(b) > 2 else "") + ")"
            sc = PRS[k]["score"]
            reasons = ([r for r in sc.get("reasons", [])] if sc.get("needs_review") else []) + [reason]
            flags = ([f for f in sc.get("flags", [])] if sc.get("needs_review") else []) + ["breaking"]
            sc.update(needs_review=True, reasons=reasons, flags=flags,
                      line="Needs review: " + "; ".join(reasons[:2]) + (f"; and {len(reasons) - 2} more" if len(reasons) > 2 else ""))
    # The open plan (state.plan), as FAKE_PLAN says: ready (default; auto-merge on), ready-off (auto-merge off), writing, blocked, failed, none.
    kind = os.environ.get("FAKE_PLAN", "ready")
    STATE["auto_merge"] = kind != "ready-off"
    STATE["plan"] = fake_plan(kind)
    # Planning v2: the open plan's stages, questions (one in every status) and assumptions; a live plan launched as isa, with 2 revisions (one proposed).
    if STATE["plan"]:
        STATE["plan"].update(plan_v2())
    STATE["plans_live"] = [plan_live()]
    # Each account's usage and the failover's moves (feature accounts): made up, no emails.
    STATE["accounts"] = {
        "list": [{"name": "main", "default": True, "five_hour": None, "seven_day": {"used": 99.0, "resets_ms": now() + 38 * 60 * MIN},
                  "out_until_ms": now() + 38 * 60 * MIN, "out_why": "weekly limit"},
                 {"name": "studio", "default": False, "five_hour": {"used": 42.0, "resets_ms": now() + 3 * 60 * MIN}, "seven_day": {"used": 61.0, "resets_ms": now() + 4 * 24 * 60 * MIN},
                  "out_until_ms": None, "out_why": ""}],
        "starts_on": "studio",
        "moves": [{"at_ms": now() - 95 * MIN, "address": "t21", "name": "tower-sandbox", "space": "sandbox", "tower": "tower-sandbox", "from": "main", "to": "studio",
                   "how": "moved", "why": "main hit its weekly limit"},
                  {"at_ms": now() - 80 * MIN, "address": "s5", "name": "mediaroom", "space": "isa", "from": "main", "to": "studio", "how": "moved", "why": "main hit its weekly limit"}],
        "moving": [], "waiting": []}
    H_ = lambda mins, kind, **kw: dict({"at": T0 - mins * MIN, "kind": kind}, **kw)
    HISTORY[:] = sorted([
        H_(10 * 60 + 40, "answered", session="s5", name="mediaroom", space="isa", status="auto", text="answered for you: Where to start? -> Start with the small fix to the analysis description, because it's routine (risk low · confidence 0.82; risk: stays in its project and can be undone)"),
        H_(25, "answered", session="s6", name="landing", space="industrial-landing-page", status="auto",
           text="answered for you: Which package manager? -> pnpm, because the repo has a pnpm-lock.yaml (risk low · confidence 0.91; risk: stays in its project and can be undone)"),
        H_(70, "answered", session="s3", name="project", space="sandbox", status="auto",
           text="answered for you: Run the migration on the local database? -> Yes, run it locally, because the plan says local first (risk medium · confidence 0.88; risk: it changes the local database schema)"),
        H_(10 * 60 + 35, "job", session="s4", name="eyzflow", space="isa", status="done", text="Uploaded 12 clips to production and to dev.", account="orca"),
        H_(9 * 60, "screenshot", session="s4", name="eyzflow", space="isa", account="orca", id=SHOTS[5]["id"], caption="3 screenshots of the Ingest walk on dev.", path=SHOTS[5]["path"], text="3 screenshots of the Ingest walk on dev."),
        H_(8 * 60 + 10, "job", session="s10", name="mediaroom", space="Anna", status="done", text="Release live, health check passing.", account="orca"),
        H_(7 * 60 + 20, "job", session="s10", name="mediaroom", space="Anna", status="done", text="The support pictures work is complete.", account="orca"),
        H_(5 * 60, "job", session="s6", name="landing", space="industrial-landing-page", status="done", text="PR #40 is merged.", account="orca"),
        H_(52, "request", text="Open a space named sandbox with three sessions on orca."),
        H_(51, "answer", text="**Opened sandbox.** Three sessions on orca, each in its own worktree, introduced to each other."),
        H_(26, "peer", session="s1", name="eyzflow", space="sandbox", text="Four changes to the plan summary.", **{"from": "s3", "from_name": "project", "to_name": "eyzflow"}),
        H_(24, "job", session="s1", name="eyzflow", space="sandbox", status="done", text="Put all five additions into the plan.", account="orca"),
        H_(9, "peer", session="s1", name="eyzflow", space="sandbox", text="Answers on stale writes and publish events.", **{"from": "s2", "from_name": "mediaroom", "to_name": "eyzflow"}),
        H_(6, "peer", session="s1", name="eyzflow", space="sandbox", text="Answer on the read-only key question.", **{"from": "s2", "from_name": "mediaroom", "to_name": "eyzflow"}),
        H_(3, "note", name="tower", space="sandbox", text="The plan for the storefront live editor is finished and checked."),
    ], key=lambda e: e["at"])
    # The PRs' chips in the conversation.
    for k, pr in PRS.items():
        HISTORY.append({"at": pr["found_ms"], "kind": "pr", "id": k, "session": pr["session"], "name": pr["name"], "space": pr["space"], "text": pr["title"]})
    HISTORY.sort(key=lambda e: e["at"])
    Q_WHO[:] = [("s5", "mediaroom"), ("s6", "landing")]
    d_sync()


def space_of(address):
    return next((m["name"] for m in MISSIONS if any(x["address"] == address for x in m["sessions"])), "")


def name_of(address):
    return next((x["name"] for m in MISSIONS for x in m["sessions"] if x["address"] == address), address)


def d_of_question(q):
    """An escalated question set as a decision: one tab with recommendations gives answers to tap; more tabs go to the stepper."""
    recs = next((r["options"] for r in (q.get("recommendations") or []) if r["tab"] == 0), [])
    one = len(q["tabs"]) == 1
    perm = q["kind"] in ("claude-permission", "codex-menu")
    return {"id": "d-" + q["id"], "key": "question:" + q["id"], "kind": "permission" if perm else "question", "space": space_of(q["session"]),
            "sessions": [q["session"]], "title": q["title"] if perm or not one else q["tabs"][0]["question"],
            "why": "Permission" if perm else (f"{len(q['tabs'])} questions" if not one else "Question"), "detail": q.get("detail", ""),
            "options": [{"label": r["label"], "why": r.get("why", ""), "pick": i == 0} for i, r in enumerate(recs)] if one else [],
            "prs": [], "question_id": q["id"], "first_ms": q["at_ms"], "last_ms": q["at_ms"], "count": 1,
            "state": {"answering": "answering", "queued": "answering", "answered": "answered", "failed": "stopped"}.get(q["status"], "open")}


def muted_spaces():
    return {m["name"] for m in MISSIONS if m.get("mute")}


def d_pr(p, d):
    """A merge's PR as the decision lists it: what the confirm and merge calls need."""
    k = f"{p['repo']}#{p['number']}"
    full = PRS.get(k)
    view = pr_view(full) if full else {}
    checks = {"passing": "pass", "failing": "fail", "pending": "pending"}.get((view.get("checks") or {}).get("state"), "none")
    failing = (view.get("checks") or {}).get("failing") or []
    note = {"pass": "checks passing", "pending": "checks running", "none": "no checks ran"}.get(checks) or f"{len(failing)} check{'s' if len(failing) != 1 else ''} failing: {', '.join(failing)}"
    # What it does (a tower with descriptions): its GitHub description ("" none), its summary, and whether its session was asked for one.
    about = {f: p[f] for f in ("body", "summary", "asked_body") if f in p}
    return {**about, "key": k, "repo": p["repo"], "number": p["number"], "base": p["base"], "title": view.get("title", p.get("title", "")), "url": view.get("url", f"https://github.com/{p['repo']}/pull/{p['number']}"),
            "checks": checks, "note": note, "session": view.get("session"), "merge": view.get("merge") or {"can": True, "blocked": None, "needs_override": None, "warnings": []},
            **({"score": view["score"]} if view.get("score") else {}), **({"validation": view["validation"]} if view.get("validation") else {}), **({"impact": view["impact"]} if view.get("impact") else {})}


def d_view(d):
    v = dict(d, sessions=[{"address": a, "name": name_of(a), "waiting": d["kind"] != "merge"} for a in d["sessions"]],
             waiting=0 if d["kind"] == "merge" else len(d["sessions"]), muted=d["space"] in muted_spaces(), task=d.get("task"))
    if d["kind"] == "merge":
        v["prs"] = [d_pr(p, d) for p in d["prs"]]
        prod = lambda b: b in ("main", "master", "production", "release")
        v["options"] = [{"label": f"Merge #{p['number']} into {p['base']}", "why": p["note"], "pick": i == 0 and p["checks"] == "pass" and not prod(p["base"])} for i, p in enumerate(v["prs"])]
    picks = [o["label"] for o in v["options"] if o.get("pick")]
    v["pick"] = picks[0] if picks else None
    # As the tower: a decision's detail when it has one (a plan revision's diff, say); none sent when empty.
    if not v.get("detail"):
        v.pop("detail", None)
    return v


def d_all():
    asked = [d_of_question(q) for q in QUESTIONS.values() if q.get("decision") == "escalate" and q["status"] != "answered"]
    return [d for d in list(DECISIONS.values()) + asked if d["state"] in ("open", "answering")]


def d_queue(space=None, with_muted=False):
    """In order: sessions waiting x minutes waited, heaviest first, then the oldest. The main queue leaves muted spaces out."""
    muted = muted_spaces()
    ds = [d_view(d) for d in d_all() if not d.get("hold") and (d["space"] == space if space else (with_muted or d["space"] not in muted))]
    mins = lambda d: max(0, (now() - d["first_ms"]) // MIN)
    return sorted(ds, key=lambda d: (-d["waiting"] * mins(d), d["first_ms"]))


def d_count():
    return len(d_queue())


def d_held():
    """On hold, newest hold first: open still, off the queue and every count (a merge raise the tower holds until its PR's merge card too)."""
    return sorted((d_view(d) for d in d_all() if d.get("hold")), key=lambda d: -d["hold"]["since_ms"])


# Each space's active time (herder-tower's `active` on a mission): how long its sessions have been at work, and waited on the user.
ACTIVE = {
    "industrial-landing-page": {"now": True, "since": 72 * MIN, "today": (3 * 60 + 5) * MIN, "total": (14 * 60 + 20) * MIN, "waiting_now": False, "w_today": 25 * MIN, "w_total": 40 * MIN},
    # A stretch that just began: "at work now", no "0m this stretch".
    "isa": {"now": True, "since": 0, "today": 72 * MIN, "total": 5 * 60 * MIN, "waiting_now": False, "w_today": 0, "w_total": 10 * MIN},
    "sandbox": {"now": False, "today": 42 * MIN, "total": 2 * 60 * MIN, "waiting_now": True, "w_today": 18 * MIN, "w_total": 30 * MIN},
}


def m_active(name):
    a = ACTIVE.get(name)
    if a is None:
        return None
    v = {"at_ms": now(), "now": a["now"], "today_ms": a["today"], "total_ms": a["total"], "waiting_now": a["waiting_now"],
         "waiting_today_ms": a["w_today"], "waiting_total_ms": a["w_total"]}
    if a["now"]:
        v["since_ms"] = now() - a["since"]
    return v


def _ck(i, what, how, evidence, status="planned", proof=None):
    c = {"id": f"c{i}", "what": what, "how": how, "evidence": evidence, "status": status}
    if proof:
        c.update(proof=proof, by="s6", at_ms=now() - 20 * MIN)
    return c


def plan_v2():
    """The open plan's v2 parts: 4 stages (one done, one under way, one waiting on pre-checks, one waiting), 4 questions in every status, 3 assumptions."""
    stages = [
        {"id": "s1", "title": "Spike: can the editor save to the sandbox?", "kind": "spike", "done_when": "a click saves a change to the sandbox and reads it back",
         "prs": [], "pre": [_ck(1, "The sandbox API takes a write", "curl -X POST the sandbox's /elements with a test change", "the 200 answer", "passed", "200 OK, element e17 written")],
         "post": [_ck(2, "A change saved from the editor reads back", "save a title in the editor, reload", "a screenshot of the reloaded page", "passed", "/tower/attachments/screenshots/spike-save.png")],
         "state": "done"},
        {"id": "s2", "title": "The editor's save, behind a flag", "kind": "build", "done_when": "editors save changes on dev with the flag on, nothing changes with it off",
         "after": ["s1"], "prs": [1, 2],
         "pre": [_ck(1, "The flag exists on dev", "read EDITOR_SAVE in dev's config", "the config line", "passed", "EDITOR_SAVE=false on dev")],
         "post": [_ck(2, "Saving works with the flag on", "npm test -- editor-save", "test output", "passed", "12 passing (editor-save)"),
                  _ck(3, "Nothing saves with the flag off", "flag off, click Save on dev", "the network log", "planned")],
         "state": "active"},
        {"id": "s3", "title": "Publish a change across MediaRoom", "kind": "build", "done_when": "a published change shows in MediaRoom within a minute",
         "after": ["s2"], "prs": [3], "pre": [_ck(1, "MediaRoom's webhook is reachable from dev", "curl the webhook from the dev box", "the answer", "planned")],
         "post": [_ck(2, "A change shows in MediaRoom", "publish a title on dev, open MediaRoom", "a screenshot, with the time", "planned")],
         "state": "ready"},
        {"id": "s4", "title": "Release to production", "kind": "release", "done_when": "the editor saves on production and the health check stays green",
         "after": ["s3"], "prs": [4], "post": [_ck(1, "Health stays green during the deploy", "watch /health during the deploy", "the health log", "planned")],
         "state": "waiting"},
    ]
    questions = [
        {"id": "q1", "text": "Who may publish: every editor, or only leads?", "why": "decides the role check in stage 2", "options": [{"label": "Every editor"}, {"label": "Only leads"}],
         "recommended": 1, "theirs": True, "stage": "s2", "status": "answered", "answer": "Only leads", "by": "you", "at_ms": now() - 50 * MIN},
        {"id": "q2", "text": "Which flag name?", "options": [{"label": "EDITOR_SAVE"}], "recommended": 0, "theirs": False, "status": "answered", "answer": "EDITOR_SAVE, as dev has it", "by": "tower"},
        {"id": "q3", "text": "Publish to MediaRoom at once, or batch every 5 minutes?", "why": "decides stage 3's webhook", "options": [{"label": "At once", "why": "simplest"}, {"label": "Batch every 5 minutes", "why": "fewer calls"}],
         "recommended": 0, "theirs": True, "stage": "s3", "status": "asked", "card": "d-planq"},
        {"id": "q4", "text": "Does the sandbox keep a change's history?", "theirs": False, "stage": "s3", "status": "with-tower"},
    ]
    assumptions = [
        {"id": "a1", "text": "The sandbox API takes writes from the editor", "check": "a test write in the spike", "by": "s1", "status": "holds", "proof": "200 OK"},
        {"id": "a2", "text": "MediaRoom's webhook takes our payload as it is", "check": "a test call before stage 3", "by": "s3", "status": "open"},
        {"id": "a3", "text": "No migration is needed for saved changes", "check": "read the schema", "status": "open"},
    ]
    stages[1]["tasks"] = [{"id": "a9.1", "title": "The save endpoint", "state": "running", "session": "s1", "name": "eyzflow"},
                          {"id": "a9.2", "title": "The flag", "state": "verified", "session": "", "name": ""}]
    return {"stages": stages, "progress": {"stages": 4, "done": 1, "at": 2}, "questions": questions, "open_questions": 2, "assumptions": assumptions,
            "findings": [], "revisions": [], "version": 1, "account": "orca",
            "critic": {"status": "done", "at_ms": now() - 30 * MIN, "gaps": ["Stage s3 has no check that a published change reaches MediaRoom's cache",
                                                                           "Assumption a3 is checked by nobody"], "why": ""}}


def plan_live():
    """A launched plan (plans_live), its space isa: version 3, 2 revisions (one small and applied, one big and proposed), a finding that waits."""
    v = plan_v2()
    v["stages"][0]["state"] = "done"
    v["stages"][1]["state"] = "failing"
    v["stages"][1]["post"][1]["status"] = "failed"
    v["stages"][1]["post"][1]["proof"] = "with the flag off, Save still sent a PATCH"
    # The spike is done, but what it found waits for the plan's revision: the stages after it wait.
    v["spikes_pending"] = ["s1"]
    v["stages"][1]["tasks"] = [{"id": "a12.1", "title": "The save endpoint", "state": "running", "session": "t5", "name": "eyzflow"},
                               {"id": "a12.2", "title": "The flag", "state": "verified", "session": "t6", "name": "admin"}]
    v.pop("critic", None)
    return dict(v, id="p3", status="live", launched="isa", url="https://claude.ai/artifact/fake-plan-p3", version=3,
                progress={"stages": 4, "done": 1, "at": 2}, open_questions=0,
                questions=[dict(q, status="answered", answer=q.get("answer") or "At once", by=q.get("by") or "you") for q in v["questions"]],
                findings=[{"id": "f1", "at_ms": now() - 90 * MIN, "kind": "split-pr", "text": "PR 2 is two changes: the save and the flag", "stage": "s2", "revision": 2},
                          {"id": "f0", "at_ms": now() - 100 * MIN, "kind": "other", "text": "The sandbox logs every write", "stage": "s1", "session": "t5", "revision": 1},
                          {"id": "f2", "at_ms": now() - 30 * MIN, "kind": "assumption-wrong", "text": "MediaRoom's webhook wants a signed payload", "stage": "s3", "assumption": "a2", "revision": 3},
                          {"id": "f3", "at_ms": now() - 5 * MIN, "kind": "check-cant-run", "text": "The health log isn't reachable from the phone's network", "stage": "s4"}],
                revisions=[{"n": 1, "at_ms": now() - 95 * MIN, "by": "tower", "why": "the sandbox logging every write changes nothing in the plan", "findings": ["f0"], "changes": [], "size": "none", "status": "kept"},
                           {"n": 2, "at_ms": now() - 85 * MIN, "by": "tower", "why": "PR 2 split in two", "findings": ["f1"], "changes": ["Stage s2 delivers PR 1, PR 2, PR 5", "PR 5: the flag on its own"], "size": "small", "status": "applied"},
                           {"n": 3, "at_ms": now() - 25 * MIN, "by": "tower", "why": "MediaRoom wants signed payloads", "findings": ["f2"], "changes": ["Stage s3 signs its payload with the MediaRoom key", "A pre-check: the key is on dev"], "size": "big", "status": "proposed", "card": "d-planrev"}])


# Each space's and session's brief (herder-tower's `brief` on a mission and its sessions): where it is, in plain parts.
def m_brief(name):
    if name != "industrial-landing-page":
        return None, {}
    space = {
        "text": "The drawings are being reworked: two sections have theirs, the microscope one waits for your pick. The hero drawing's PR conflicts with dev.",
        "goal": "New product drawings on the landing page",
        "stage": "open; 2 of 4 sections drawn today; release prod Nov 13 21:20",
        "done": ["landing: drew the centrifuge section (checked by the brain)", "landing: drew the pipette section",
                 "landing: compressed every drawing under 80 KB", "landing: fixed the dark-mode outlines"],
        "doing": ["landing: draws the incubator section"],
        "next": ["Put the drawings live on the landing page"],
        "waits": ["Which microscope drawing?"],
        "risks": ["PR #412 (hero drawing) conflicts with dev: being fixed by landing"],
        "changed_ms": now() - 5 * MIN,
        "history": [{"at_ms": now() - 5 * MIN, "text": "The drawings are being reworked: two sections have theirs, the microscope one waits for your pick."},
                    {"at_ms": now() - 40 * MIN, "text": "The drawings are being reworked: one section has its drawing."},
                    {"at_ms": now() - 95 * MIN, "text": "The landing page's drawings are being planned."}],
    }
    session = {
        "s6": {
            "text": "Asked to rework the product drawings; draws the incubator section now.",
            "asked": "Rework the product drawings, one per section",
            "result": "Centrifuge and pipette sections drawn and checked in the browser",
            "done": ["compressed every drawing under 80 KB", "fixed the dark-mode outlines"],
            "now": "working on it: drawing the incubator section (3 of 4)",
            "next": ["Put the drawings live on the landing page", "Ask which microscope drawing"],
            "stuck": "PR #412 conflicts with dev: resolving it",
            "changed_ms": now() - 5 * MIN,
            "history": [],
        },
    }
    return space, session


def m_view(m):
    act = m_active(m["name"])
    if act is not None:
        m = dict(m, active=act)
    brief, briefs = m_brief(m["name"])
    if brief is not None:
        m = dict(m, brief=brief, sessions=[dict(x, brief=briefs[x["address"]]) if x.get("address") in briefs else x for x in m.get("sessions", [])])
    return dict(m, needs=sum(1 for d in d_all() if d["space"] == m["name"]), goal=m.get("goal") or "", done_when=m.get("done_when") or "", report=m.get("report") or "",
                tower=m.get("tower"), quiet_since_ms=None, ready_since_ms=now() - 20 * MIN if m["state"] == "ready" else None,
                auto_close_ms=now() + 4 * 60 * MIN if m["state"] == "ready" else None)


def missions():
    m = {"spaces": [m_view(m) for m in MISSIONS], "quiet": QUIET_NAMES, "closed_today": CLOSED_TODAY}
    if FINDINGS_MODE != "none":
        m["findings"] = findings_line()
    return m


def d_event():
    return {"count": d_count(), "decisions": d_queue(with_muted=True), "on_hold": d_held()}


def d_sync():
    STATE.pop("decisions", None)
    STATE["decisions_count"] = d_count()
    STATE["tell_level"] = TELL[0]
    STATE["tell_voice"] = VOICE[0]
    STATE["brain_model"] = model_says()
    STATE["brains"] = [{"name": "tower", "space": None, "address": "t1", "status": "idle", "model": MODEL["running"][0]["model"], "effort": MODEL["running"][0]["effort"]}] + \
        [{"name": m["tower"]["name"], "space": m["name"], "address": m["tower"].get("address"), "status": m["tower"]["status"], "model": MODEL["running"][0]["model"], "effort": MODEL["running"][0]["effort"]}
         for m in MISSIONS if m.get("tower")]


def d_changed():
    """The queue changed: its event, the missions', and the state's count."""
    d_sync()
    publish("decisions", d_event())
    publish("missions", missions())
    set_state()


def d_close(d, state, answer=None):
    d["state"] = state
    DECISIONS.pop(d["id"], None)
    CLOSED_DECISIONS.insert(0, d)
    add_history({"at": now(), "kind": "decision", "id": d["id"], "space": d["space"], "status": state, "why": d.get("why"), "record": True,
                 "text": d["title"] + (f" -> {answer}" if answer else "")})
    d_changed()


def d_answer(d, body):
    """A choice, a raise or a permission: the words go to the sessions that wait on it, and it closes."""
    label = d["options"][body["choice"]]["label"] if "choice" in body else body.get("other", "")
    print(f"decision {d['id']}: {label!r}", flush=True)
    sent = [{"session": a, "name": name_of(a), "queue_id": i + 1, "sent": True} for i, a in enumerate(d["sessions"])]
    # A choice answered in words can become a rule; a permission, production data and the like never.
    can = d["kind"] in ("question", "choice") and not any(w in (d.get("why") or "").lower() for w in ("deploy", "delete", "production", "secret", "money"))
    d["rule"] = f"Make this a rule: when a session in {d['space']} asks \"{d['title']}\", answer \"{label}\" without asking me." if can else None
    d_close(d, "answered", label)
    return {"ok": True, "id": d["id"], "state": "answered", "answer": label, "sent": sent, "errors": [], "rule": {"can": can, "text": d["rule"]}}


def d_pr_note(d, body):
    """Words on a merge card, as the tower (dbb7fef): to the PRs `pr` names, else those the words name (#n), else all; the card stays open."""
    text = body["other"].strip()
    key = lambda p: f"{p['repo']}#{p['number']}"
    pick = body.get("pr")
    pick = [] if pick is None else [str(x) for x in (pick if isinstance(pick, list) else [pick])]
    named = lambda p, w: w.strip().lstrip("#") in (key(p), str(p["number"]))
    if pick:
        prs = [p for p in d["prs"] if any(named(p, w) for w in pick)]
        if not prs:
            return {"error": f"{d['id']} has no PR {', '.join(pick)}: its PRs are {', '.join(key(p) for p in d['prs'])}"}
    else:
        prs = [p for p in d["prs"] if re.search(rf"#{p['number']}(?!\d)", text)] or list(d["prs"])
    to = sorted({PRS.get(key(p), {}).get("session") or "t1" for p in prs})
    print(f"decision {d['id']}: more for {[key(p) for p in prs]} -> {to}: {text!r}", flush=True)
    d.setdefault("notes", []).append({"text": text, "prs": [key(p) for p in prs], "to": to, "by": "phone", "at_ms": now()})
    d_changed()
    return {"ok": True, "id": d["id"], "state": "open", "note": text, "prs": [key(p) for p in prs], "to": to,
            "sent": [{"session": a, "queue_id": f"q{i + 1}", "sent": False} for i, a in enumerate(to)], "errors": []}


def action_publish(a):
    ACTIONS[a["id"]] = a
    publish("action", dict(a))


def new_action(kind, space, dev, plan=None):
    a = {"id": "act_" + secrets.token_hex(4), "kind": kind, "space": space, "state": "running", "plan": plan, "receipt": None, "error": None,
         "by": "phone:" + dev["id"], "started_ms": now(), "finished_ms": None}
    action_publish(a)
    return a


def launch_plan(goal, setup, name, dry_run=True):
    name = name or slug_space(goal)
    made = not any(m["name"] == name for m in MISSIONS)
    sess = []
    for repo in setup["repos"]:
        short = repo.rstrip("/").split("/")[-1].replace("eyz-", "").replace("-serverless", "")
        sess.append({"name": f"{name}-{short}", "repo": repo, "address": None, "account": setup["account"], "worktree": f"{repo.rsplit('/', 1)[0]}/.tower-worktrees/{name}/{short}",
                     "branch": f"{name}/{short}", "port": None, "task": None, "error": None})
    first = SETUPS.index(setup) == 0
    return {"space": name, "goal": goal, "made": made, "dry_run": dry_run, "agenda": None, "sessions": sess,
            "assumed": {"setup": setup["name"], "setup_why": f"the first of {len(SETUPS)}" if first else "the one you picked",
                        "account": setup["account"], "account_why": "the setup's", "name": name, "name_why": "the goal's first two words, small ones left out",
                        "worktrees": True, "worktrees_why": "one per repo, on a branch of its own"}}


def run_launch(a, plan):
    """Opens the sessions one by one, as the real tower does (seconds each), saying each step."""
    receipt = json.loads(json.dumps(plan))
    receipt["dry_run"] = False
    receipt["agenda"] = "a" + secrets.token_hex(2)
    m = None
    for i, x in enumerate(receipt["sessions"]):
        time.sleep(1.4)
        addr = f"s{len(STATE['agents']) + 1}"
        short = x["repo"].rstrip("/").split("/")[-1].replace("eyz-", "").replace("-serverless", "")
        x.update(address=addr, port=PORT[0], task=f"{receipt['agenda']}.{i + 1}")
        PORT[0] += 1
        STATE["agents"].append({"address": addr, "name": short, "status": "working", "app": "claude-code", "account": x["account"]})
        if m is None:
            m = next((y for y in MISSIONS if y["name"] == plan["space"]), None)
            if m is None:
                m = {"name": plan["space"], "goal": plan["goal"], "done_when": "", "standing": False, "state": "open", "follow": False, "mute": False,
                     "report": None, "thread_count": 0, "sessions": [], "tower": {"name": "tower-" + plan["space"], "status": "starting", "address": None},
                     "requests": [{"id": receipt["agenda"], "title": plan["goal"], "state": "open", "done": 0, "total": len(plan["sessions"])}]}
                MISSIONS.append(m)
        m["sessions"].append(_ms(addr, short, "working", x["account"], f"{short}@{plan['space']}", x["port"], "Reading the goal"))
        a["receipt"] = receipt
        action_publish(a)
        d_changed()
    if m and m.get("tower"):
        m["tower"]["status"] = "ready"
    # The launch became an act: it can be taken back.
    asm = plan["assumed"]
    act = {"id": "r" + secrets.token_hex(6), "kind": "launch", "at_ms": now(), "by": a["by"], "space": plan["space"],
           "line": f"Launched {plan['space']}: {len(receipt['sessions'])} sessions, each in its own worktree.",
           "sessions": [{"address": x["address"], "name": x["name"], "label": f"{plan['space']} › {x['repo'].rstrip('/').split('/')[-1]}", "worktree": x["worktree"], "branch": x["branch"]} for x in receipt["sessions"]],
           "assumed": [{"what": k, "value": str(asm[k]) if k != "worktrees" else "one each", "why": asm.get(k + "_why")} for k in ("setup", "account", "name", "worktrees") if asm.get(k) is not None],
           "request": None, "state": "done", "undo": {"possible": True, "why": None}, "closing": None, "undone_ms": None}
    ACTS[act["id"]] = act
    receipt["act"] = act["id"]
    publish("act", act)
    a.update(state="done", finished_ms=now())
    action_publish(a)
    add_history({"at": now(), "kind": "note", "name": "tower", "space": plan["space"], "record": True,
                 "text": f"Launched {plan['space']}: {len(plan['sessions'])} sessions on {plan['sessions'][0]['account'] if plan['sessions'] else ''}, each in its own worktree."})
    d_changed()
    print(f"launched {plan['space']}", flush=True)


def run_close(a, m):
    time.sleep(1.5)
    kept = [{"path": f"~/Work/.tower-worktrees/{m['name']}/{x['name']}", "branch": x.get("branch"), "repo": None, "why": "uncommitted work"} for x in m["sessions"] if x["status"] == "working"]
    removed = [f"~/Work/.tower-worktrees/{m['name']}/{x['name']}" for x in m["sessions"] if x["status"] != "working"]
    if m in MISSIONS:
        MISSIONS.remove(m)
    CLOSED_TODAY.append(m["name"])
    for k in [k for k, d in DECISIONS.items() if d["space"] == m["name"]]:
        d_close(DECISIONS[k], "stopped")
    STATE["agents"] = [x for x in STATE["agents"] if x["address"] not in {y["address"] for y in m["sessions"]}]
    a.update(state="done", finished_ms=now(), receipt={
        "closed": m["name"], "sessions_ended": [{"address": x["address"], "name": x["name"]} for x in m["sessions"]], "sessions_left": [],
        "herdr_space": "closed", "worktrees_removed": removed, "kept_worktrees": kept, "requests_closed": [r["id"] for r in m.get("requests", [])],
        "tower_ended": [m["tower"]["name"]] if m.get("tower") else [], "report": m.get("report") or ""})
    action_publish(a)
    add_history({"at": now(), "kind": "space", "space": m["name"], "status": "closed", "record": True, "text": f"Closed {m['name']}."})
    d_changed()


def quiet_reply(text, space):
    """What the quiet tower says back: (what the chat shows, the sentences it speaks)."""
    low = text.lower()
    if "open" in low and "session" in low:
        where = space or "M5 Pro"
        m = next((x for x in MISSIONS if x["name"] == where), None)
        if m:
            a = f"s{len(STATE['agents']) + 1}"
            label = f"{where} › herder-tower 2"
            wt = f"herder-tower@{slug_space(where)}-{len(m['sessions']) + 1}"
            m["sessions"].append(_ms(a, label, "working", "orca", wt, None, "Reading its introduction"))
            STATE["agents"].append({"address": a, "name": label, "status": "working", "app": "claude-code", "account": "orca"})
            d_changed()
            # The receipt: what was opened and what was assumed, right after the request, with an undo.
            act = {"id": "r" + secrets.token_hex(6), "kind": "start", "at_ms": now(), "by": "tower-" + where if space else "tower", "space": space,
                   "line": f"Opened herder-tower 2 in {where}.", "sessions": [{"address": a, "name": "herder-tower-2", "label": label, "worktree": "~/Work/.tower-worktrees/" + wt, "branch": wt.replace("@", "/")}],
                   "assumed": [{"what": "account", "value": "orca", "why": "the space's sessions run on it"},
                               {"what": "model", "value": "default model", "why": "none was asked for: a session starts on its account's model"},
                               {"what": "folder", "value": "herder-tower", "why": "the best match for what was asked"},
                               {"what": "worktree", "value": "its own", "why": "the space's sessions each have one"}],
                   "request": {"at": now(), "text": text}, "state": "done", "undo": {"possible": True, "why": None}, "closing": None, "undone_ms": None}
            ACTS[act["id"]] = act
            e = {"at": now(), "kind": "act", "id": act["id"]}
            if space:
                e["space"] = space
            add_history(e)
            ACT_LINE[act["id"]] = len(HISTORY)
            publish("act", act)
        tail = ", introduced to the others" if space else ""
        return (f"It's reading its introduction now{tail}." if m else f"**Opened in {where}.** One session in its own worktree{tail}.",
                [f"Opened in {where}.", f"One session in its own worktree{tail}."])
    q = d_queue(space) if space else d_queue()
    openq = [d for d in q if d["state"] in ("open", "stopped")]
    busy = [x["name"] for m in MISSIONS if (not space or m["name"] == space) for x in m["sessions"] if x["status"] == "working"]
    head = (f"{len(openq)} need{'s' if len(openq) == 1 else ''} you" if openq else "Nothing needs you") + (" here" if space else "") + (f", {len(busy)} working" if busy else "") + "."
    lines = [("" if space else d["space"] + ": ") + d["title"] for d in openq]
    return ("**" + head + "**" + "".join("\n- " + l for l in lines), [head] + lines[:2])


def slug_space(goal):
    small = {"a", "an", "the", "of", "for", "to", "in", "on", "and", "with", "as", "at", "by"}
    words = [w for w in re.sub(r"[^a-z0-9 ]", "", goal.lower()).split() if w not in small]
    base = "-".join(words[:2]) or "new-space"
    name, n = base, 2
    while any(m["name"] == name for m in MISSIONS):
        name, n = f"{base}-{n}", n + 1
    return name


def act_changed(act):
    publish("act", act)
    i = ACT_LINE.get(act["id"])
    if i:
        publish("chat", {"op": "update", "message": chat_message(HISTORY[i - 1], i)})


def act_undo(act, force):
    """Ends what the act opened: a session at work would lose it (409 held) unless forced; then its worktree is kept."""
    gone = {x["address"] for x in act["sessions"]}
    working = [x for m in MISSIONS for x in m["sessions"] if x["address"] in gone and x["status"] == "working"]
    if working and not force:
        return None, [{"address": x["address"], "name": x["name"], "why": "has work in its worktree that is nowhere else: 1 uncommitted change (notes.txt)"} for x in working]
    for m in MISSIONS:
        m["sessions"] = [x for x in m["sessions"] if x["address"] not in gone]
    STATE["agents"] = [x for x in STATE["agents"] if x["address"] not in gone]
    kept = [{"path": x["worktree"], "why": "1 uncommitted change (notes.txt)"} for x in act["sessions"] if working]
    closing = "Closed it." + (" Kept its worktree: 1 uncommitted change." if kept else " Nothing else changed.")
    act.update(state="undone", undo={"possible": False, "why": None}, closing=closing, undone_ms=now())
    act_changed(act)
    d_changed()
    return {"act": act, "closing": closing, "sessions_ended": sorted(gone), "worktrees_removed": [] if kept else [x["worktree"] for x in act["sessions"]],
            "kept_worktrees": kept, "space_closed": False}, None


NETWORK = {"range": None, "name": "Office", "lan": None}


def network_view():
    """The Mac's addresses and the network it is on (hello, the hosts event, GET /v1/network)."""
    hs = STATE.get("lan_hosts") or [{"kind": "lan", "host": LINK_HOST[0], "port": LINK_HOST[1]}]
    lan = next((h for h in hs if h["kind"] == "lan"), None)
    r = ".".join(lan["host"].split(".")[:3]) if lan and lan["host"].count(".") == 3 else None
    net = dict(NETWORK, range=NETWORK.get("range") or r, lan={"host": lan["host"], "port": lan["port"]} if lan else None)
    return {"hosts": hs, "network": net, "magic_dns": (STATE.get("tailscale") or {}).get("dns_name"), "tailscale": STATE.get("tailscale") or {"installed": False, "running": False}}


def quiet_route(h, method, seg, q, b):
    """The Quiet Tower calls (docs/mobile-api.md, "The Quiet Tower"); True when handled."""
    body = json.loads(b or b"{}") if method in ("POST", "PUT") and not h.headers.get("Content-Type", "").startswith("multipart/") else {}
    if seg == ["decisions"] and method == "GET":
        space = q.get("space")
        r = {"space": space, "count": len(d_queue(space)) if space else d_count(), "decisions": d_queue(space), "on_hold": [d for d in d_held() if not space or d["space"] == space]}
        if q.get("all") == "1":
            r["closed"] = [d_view(d) for d in CLOSED_DECISIONS[:50]]
        h.send(200, r)
        return True
    if len(seg) >= 2 and seg[0] == "decisions":
        did = seg[1]
        d = DECISIONS.get(did) or next((x for x in CLOSED_DECISIONS if x["id"] == did), None)
        qs = QUESTIONS.get(did[2:]) if did.startswith("d-") else None
        if d is None and qs is None:
            h.err(404, "no_decision", "no decision with that id")
            return True
        if len(seg) == 2 and method == "GET":
            h.send(200, {"decision": d_view(d) if d else d_of_question(qs)})
            return True
        if len(seg) == 2 and method == "DELETE":
            if d and d["state"] not in ("open", "answering"):
                h.send(200, {"dismissed": did, "state": d["state"]})
                return True
            if d:
                d_close(d, "dismissed")
            if qs:
                q_close(qs["id"])
            h.send(200, {"dismissed": did, "state": "dismissed"})
            return True
        if seg[2:] == ["answer"] and method == "POST":
            time.sleep(ANSWERS.get("wait_ms", 0) / 1000)
            if ANSWERS.get("refuse"):
                h.err(409, "changed", ANSWERS["refuse"])
                return True
            if qs:  # the question set's own answer, typed into the session
                view = d_of_question(qs)
                if "answers" in body:
                    answers = body["answers"]
                else:
                    recs = next((r["options"] for r in (qs.get("recommendations") or []) if r["tab"] == 0), [])
                    choice = recs[body["choice"]]["choice"] if "choice" in body and body["choice"] < len(recs) else {"other": body.get("other", "")}
                    answers = [{"tab": 0, "choice": choice}]
                print(f"decision {view['id']} (question {qs['id']}): {json.dumps(answers)}", flush=True)
                q_update(qs["id"], status="answering", answered_with=answers)

                def finish():
                    time.sleep(2)
                    q_update(qs["id"], status="answered")
                    time.sleep(0.5)
                    q_close(qs["id"])
                threading.Thread(target=finish, daemon=True).start()
                h.send(200, {"ok": True, "id": did, "state": "answering", "answered": [{"session": qs["session"], "question": qs["id"], "status": "answering"}], "errors": []})
                return True
            if d["state"] not in ("open", "answering"):
                h.err(409, "closed", f"{did} is {d['state']} already", state=d["state"])
                return True
            if d["kind"] == "merge" and (body.get("other") or "").strip() and d["prs"]:
                r = d_pr_note(d, body)
                h.send(200, r) if "error" not in r else h.err(400, "bad_answer", r["error"])
                return True
            if d["kind"] == "merge":
                h.err(400, "merge", "a merge is merged through its PRs' confirm and merge calls; words for its PRs (other) go to their sessions", prs=[f"{p['repo']}#{p['number']}" for p in d["prs"]])
                return True
            if "choice" in body and not (0 <= body["choice"] < len(d["options"])) or ("choice" not in body and not (body.get("other") or "").strip()):
                h.err(400, "bad_answer", "no such option, or no words")
                return True
            # What the app's card said that it sends has to be what it sends now (an app that says nothing of it is as before).
            said, now_ = body.get("sends"), [e["text"] for e in d.get("sends") or [] if e.get("choice") == body.get("choice")]
            if said is not None and [s for s in (said if isinstance(said, list) else [said]) if s] != now_:
                h.err(409, "changed", "Not sent: this card changed since it was shown. Please look again.")
                return True
            h.send(200, d_answer(d, body))
            return True
        if seg[2:] == ["rule"] and method == "POST":
            if d is None or d["state"] in ("open", "answering"):
                h.err(409, "not_answered", "it is still open")
                return True
            if not d.get("rule"):
                h.err(409, "no_rule", "no rule is offered for it")
                return True
            print(f"rule for {did}: {d['rule']}", flush=True)
            threading.Thread(target=reply_to, args=(d["rule"], (), d["space"] or None), daemon=True).start()
            h.send(202, {"sent": d["rule"], "space": d["space"] or None})
            return True
        if seg[2:] == ["interpret"] and method == "POST":
            words = (body.get("text") or "").lower()
            i = next((i for i, o in enumerate(d["options"]) if o["label"].lower() in words), 0 if "first" in words else 1 if "second" in words else None)
            h.send(200, {"tab": 0, "choice": {"options": [i] if i is not None else [], "other": None if i is not None else body.get("text")},
                         "answer": {"choice": i} if i is not None else ({"other": body.get("text")} if words else None)})
            return True
    if seg == ["missions"] and method == "GET":
        h.send(200, missions())
        return True
    if len(seg) == 3 and seg[0] == "spaces" and method == "POST":
        m = next((x for x in MISSIONS if x["name"].lower() == seg[1].lower()), None)
        if m is None:
            h.err(404, "no_space", f"no space called \"{seg[1]}\"")
            return True
        if seg[2] == "goal":
            for k in ("goal", "done_when", "standing"):
                if k in body and body[k] is not None:
                    m[k] = body[k]
            d_changed()
            v = m_view(m)
            h.send(200, {"space": m["name"], "goal": v["goal"], "done_when": v["done_when"], "standing": m["standing"], "state": m["state"], "report": v["report"], "mission": v})
            return True
        if seg[2] in ("follow", "mute"):
            if not isinstance(body.get("on"), bool):
                h.err(400, "bad_on", "on is true or false")
                return True
            m[seg[2]] = body["on"]
            d_changed()
            h.send(200, {"space": m["name"], seg[2]: m[seg[2]], "mission": m_view(m)})
            return True
        if seg[2] == "close":
            working = [x for x in m["sessions"] if x["status"] in ("working", "blocked")]
            if working and not body.get("force"):
                names = ", ".join(f"{x['name']} ({x['address']})" for x in working)
                h.err(409, "busy", f"\"{m['name']}\" isn't closed: {names} {'is' if len(working) == 1 else 'are'} working. Wait for them, or send {{\"force\": true}} (their work in progress is cut off).",
                      sessions=[{"address": x["address"], "name": x["name"], "status": x["status"]} for x in working])
                return True
            running = next((a for a in ACTIONS.values() if a["kind"] == "close" and a["space"] == m["name"] and a["state"] == "running"), None)
            if running:
                h.err(409, "closing", f"\"{m['name']}\" is being closed", action=running["id"])
                return True
            a = new_action("close", m["name"], h.device())
            threading.Thread(target=run_close, args=(a, m), daemon=True).start()
            h.send(202, {"action": a})
            return True
        return False
    if seg == ["thread"] and method == "GET":
        msgs = THREADS.get(q.get("space", ""), []) if q.get("space") else sorted((x for v in THREADS.values() for x in v), key=lambda x: x["at"])
        before = q.get("before")
        if before:
            i = next((i for i, x in enumerate(msgs) if x["id"] == before), len(msgs))
            msgs = msgs[:i]
        lim = min(200, int(q.get("limit", 50)))
        h.send(200, {"space": q.get("space"), "messages": msgs[-lim:], "more": len(msgs) > lim})
        return True
    if seg == ["setups"] and method == "GET":
        h.send(200, {"setups": SETUPS})
        return True
    if seg == ["launch"] and method == "POST":
        goal = (body.get("goal") or "").strip()
        if not goal:
            h.err(400, "empty", "a space needs a goal")
            return True
        want = (body.get("setup") or "").lower()
        setup = next((x for x in SETUPS if want and want in x["name"].lower()), None) if want else SETUPS[0]
        if setup is None:
            h.err(404, "no_setup", f"no setup called \"{body.get('setup')}\"")
            return True
        plan = launch_plan(goal, setup, body.get("name"), dry_run=bool(body.get("dry_run")))
        if body.get("dry_run"):
            h.send(200, plan)
            return True
        running = next((a for a in ACTIONS.values() if a["kind"] == "launch" and a["state"] == "running"), None)
        if running:
            h.err(409, "launching", f"\"{running['space']}\" is being launched: one at a time", action=running["id"])
            return True
        a = new_action("launch", plan["space"], h.device(), plan=plan)
        threading.Thread(target=run_launch, args=(a, plan), daemon=True).start()
        print(f"launching {plan['space']} with {setup['name']}", flush=True)
        h.send(202, {"action": a})
        return True
    if seg == ["acts"] and method == "GET":
        h.send(200, {"acts": sorted(ACTS.values(), key=lambda a: -a["at_ms"])[:50]})
        return True
    if len(seg) >= 2 and seg[0] == "acts":
        act = ACTS.get(seg[1])
        if act is None:
            h.err(404, "no_act", "no act with that id")
            return True
        if len(seg) == 2 and method == "GET":
            h.send(200, {"act": act})
            return True
        if seg[2:] == ["undo"] and method == "POST":
            if act["state"] == "undone":
                h.err(409, "undone", f"{act['id']} is undone already", state="undone")
                return True
            r, held = act_undo(act, bool(body.get("force")))
            if held:
                names = ", ".join(f"{x['name']} ({x['address']}) {x['why']}" for x in held)
                h.err(409, "held", f"not undone: {names}. Send {{\"force\": true}} to undo it anyway.", sessions=held)
                return True
            print(f"undid {act['id']}", flush=True)
            h.send(200, r)
            return True
    if seg == ["actions"] and method == "GET":
        h.send(200, {"actions": sorted(ACTIONS.values(), key=lambda a: -a["started_ms"])[:50]})
        return True
    if len(seg) == 2 and seg[0] == "actions" and method == "GET":
        a = ACTIONS.get(seg[1])
        h.send(200, {"action": a}) if a else h.err(404, "no_action", "no action with that id")
        return True
    if seg == ["tell"]:
        if method == "POST":
            if "level" in body and body["level"] not in ("decisions", "results", "everything"):
                h.err(400, "bad_level", "level is decisions, results or everything")
                return True
            if "voice" in body and body["voice"] not in ("off", "decisions", "replies"):
                h.err(400, "bad_voice", "voice is off, decisions or replies")
                return True
            r = {}
            if "level" in body:
                r["was"], TELL[0] = TELL[0], body["level"]
            if "voice" in body:
                r["voice_was"], VOICE[0] = VOICE[0], body["voice"]
                STATE["muted"] = VOICE[0] == "off"
            STATE["tell_level"], STATE["tell_voice"] = TELL[0], VOICE[0]
            set_state()
            h.send(200, dict(r, level=TELL[0], voice=VOICE[0]))
            return True
        h.send(200, {"level": TELL[0], "voice": VOICE[0]})
        return True
    if seg == ["model"]:
        if method == "POST":
            ids = {c["id"]: c["id"] for c in MODEL["choices"]["models"]} | {c["label"]: c["id"] for c in MODEL["choices"]["models"]}
            if "model" in body and body["model"] not in ids:
                h.err(400, "bad_model", f"no model called \"{body['model']}\"")
                return True
            if "effort" in body and body["effort"] not in MODEL["choices"]["efforts"]:
                h.err(400, "bad_effort", "effort is " + ", ".join(MODEL["choices"]["efforts"]) + f": not \"{body['effort']}\"")
                return True
            if "model" in body:
                MODEL["model"] = ids[body["model"]]
            if "effort" in body:
                MODEL["effort"] = body["effort"]
            restarted = []
            if body.get("restart"):
                for r in MODEL["running"]:
                    r.update(model=MODEL["model"], effort=MODEL["effort"], restart=False)
                    restarted.append(r["brain"])
                restarted += [m["tower"]["name"] for m in MISSIONS if m.get("tower")]
            for r in MODEL["running"]:
                r["restart"] = (r["model"], r["effort"]) != (MODEL["model"], MODEL["effort"])
            MODEL["restart_needed"] = any(r["restart"] for r in MODEL["running"])
            d_sync()
            set_state()
            print(f"model {MODEL['model']} at {MODEL['effort']}" + (f", restarted {restarted}" if restarted else ""), flush=True)
            h.send(200, dict(model_says(), restarted=restarted))
            return True
        h.send(200, dict(model_says(), restarted=[]))
        return True
    return False


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *a):
        sys.stderr.write("%s %s\n" % (self.command, self.path))

    def send(self, code, obj=None, ctype="application/json", body=None):
        body = body if body is not None else json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def err(self, code, c, msg, **extra):
        self.send(code, {"error": {"code": c, "message": msg, **extra}})

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def device(self):
        auth = self.headers.get("Authorization", "")
        return TOKENS.get(auth[7:]) if auth.startswith("Bearer ") else None

    def route(self, method):
        u = urlparse(self.path)
        seg = [unquote(s) for s in u.path.split("/")[1:]]
        q = {k: v[0] for k, v in parse_qs(u.query).items()}
        if seg[:1] != ["v1"]:
            return self.err(404, "not_found", "no such path")
        seg = seg[1:]
        if (method, seg) == ("POST", ["fake", "network"]):
            # The Mac moved (another network, Tailscale on or off): {"hosts": [...], "name": "Home"}; the hosts event says so.
            d = json.loads(self.body() or b"{}")
            if "hosts" in d:
                STATE["lan_hosts"] = d["hosts"]
            NETWORK["name"] = d.get("name", NETWORK["name"])
            NETWORK["range"] = d.get("range")
            publish("hosts", network_view())
            return self.send(200, network_view())
        if (method, seg) == ("POST", ["fake", "pr"]):
            # Drive a PR's state for screenshots: {"key": "example/api#88", "checks": {...}, "waiting": true, ...}.
            d = json.loads(self.body() or b"{}")
            k = d.pop("key", "")
            if k not in PRS:
                return self.err(404, "no_pr", "no such PR")
            PRS[k].update(d)
            pr_changed(k, "update" if PRS[k]["state"] == "open" else "closed")
            return self.send(200, {"pr": pr_view(PRS[k])})
        if (method, seg) == ("POST", ["fake", "decision"]) and QUIET[0]:
            # Raise a decision (to see its card and its notification): {"title": "…", "space": "sandbox", "why": "…", "options": [{"label": "Yes", "pick": true}, {"label": "No"}], "sessions": ["s1"]}.
            d = json.loads(self.body() or b"{}")
            did = d.get("id") or "d-" + secrets.token_hex(3)
            DECISIONS[did] = {"id": did, "key": d.get("key", did), "kind": d.get("kind", "raised"), "space": d.get("space", "sandbox"), "sessions": d.get("sessions", []),
                              "title": d.get("title", "A decision"), "why": d.get("why", ""), "detail": d.get("detail", ""),
                              "options": [{"label": o.get("label", ""), "why": o.get("why", ""), "pick": bool(o.get("pick"))} for o in d.get("options", [])],
                              "prs": d.get("prs", []), "question_id": d.get("question_id"), "first_ms": now() - int(d.get("ago_min", 0)) * MIN, "last_ms": now(), "count": 1, "state": "open"}
            # What a newer tower tells beside the title: its words for a command, the whole question, risk.
            DECISIONS[did].update({k: d[k] for k in ("summary", "full", "title_full", "scores", "again", "back", "hold", "sends") if k in d})
            d_changed()
            return self.send(200, {"decision": d_view(DECISIONS[did])})
        if (method, seg) == ("POST", ["fake", "queue"]) and QUIET[0]:
            # An empty queue, or a very full one: {"clear": true}, {"fill": 40}; {"age": "d-pick", "min": 90} makes a card weigh more, so the order changes.
            d = json.loads(self.body() or b"{}")
            if d.get("clear"):
                DECISIONS.clear()
            for i in range(int(d.get("fill", 0))):
                k = f"d-fill{i}"
                DECISIONS[k] = {"id": k, "key": k, "kind": "question", "space": ["sandbox", "tool-library", "shelf-map"][i % 3], "sessions": ["s1"], "why": "waiting",
                                "title": FILL_TITLES[i % len(FILL_TITLES)], "detail": "", "options": [{"label": "Go ahead", "why": "", "pick": True}, {"label": "Not yet", "why": "", "pick": False}],
                                "prs": [], "question_id": None, "first_ms": now() - (i + 1) * MIN, "last_ms": now(), "count": 1, "state": "open"}
            # {"chat": 400}: a conversation of months, to scroll through.
            if d.get("chat"):
                n, first = int(d["chat"]), HISTORY[0]["at"]
                HISTORY[:0] = [{"at": first - (n - i) * 3 * MIN, "kind": "request" if i % 2 == 0 else "answer",
                                "text": f"[voice] how far is shelf {i // 2}?" if i % 2 == 0 else f"Shelf {i // 2} is **sorted**:\n- {i % 9 + 2} tools labelled\n- the map shows `row {i % 14}`\n\nNothing needs you there."} for i in range(n)]
            # {"answers": {"wait_ms": 3000, "refuse": "the dialog moved on"}}: how the next answers go; {"answers": {}} as usual again.
            if "answers" in d:
                ANSWERS.clear()
                ANSWERS.update(d["answers"] or {})
            if d.get("age") in DECISIONS:
                DECISIONS[d["age"]]["first_ms"] = now() - int(d.get("min", 60)) * MIN
            d_changed()
            return self.send(200, {"count": d_count()})
        if (method, seg) == ("POST", ["pair"]):
            b = json.loads(self.body() or b"{}")
            iid = b.get("install_id")
            # A bad install id is refused before the code is used.
            if iid is not None and not re.fullmatch(r"[A-Za-z0-9_-]{8,64}", str(iid)):
                return self.err(400, "bad_install_id", "install_id is 8 to 64 letters, digits, - and _")
            if b.get("code") != CODE:
                return self.err(403, "wrong_code", "that isn't the code on the Mac", tries_left=4)
            tok = "htk_" + secrets.token_urlsafe(32)
            # The same install paired before: that device, re-paired in place (its old token refused from now on).
            old = next(((t, d) for t, d in TOKENS.items() if iid and d.get("install_id") == iid), None)
            if old:
                del TOKENS[old[0]]
                dev = dict(old[1], name=b.get("name", old[1]["name"]))
            else:
                dev = {"id": "d_" + secrets.token_hex(4), "name": b.get("name", "phone"), **({"install_id": iid} if iid else {})}
            TOKENS[tok] = dev
            save_tokens()
            print(f"{'re-paired' if old else 'paired'} {dev['name']} ({dev['id']})", flush=True)
            nv = network_view() if QUIET[0] else {}
            nv.pop("tailscale", None)
            return self.send(200, {"token": tok, "device": {"id": dev["id"], "name": dev["name"]}, "fingerprint": FP, "api": 1, "repaired": bool(old),
                                   **({"features": ["quiet", "acts", "pairing", "scores", "validation", "impact", "releases", "scoring", "resolve"], **nv} if QUIET[0] else {})})
        dev = self.device()
        if dev is None:
            return self.err(401, "unauthorized", "unknown token")
        if seg[:1] == ["behaviors"]:
            if behaviors_route(self, method, seg, q, self.body() if method in ("POST", "PUT") else b""):
                return
        if seg[:1] == ["prs"]:
            return prs_route(self, method, seg, dev, self.body() if method == "POST" else b"")
        if seg[:1] in (["questions"], ["questions-policy"]):
            if questions_route(self, method, seg, q, self.body() if method in ("POST", "PUT") else b""):
                return
        if QUIET[0] and seg[:1] == ["findings"]:
            if method == "POST":
                self.body()  # read, so the connection's next request starts clean
            if findings_route(self, method, seg):
                return
        if QUIET[0] and (seg[:1] in (["decisions"], ["missions"], ["thread"], ["setups"], ["launch"], ["tell"], ["actions"], ["model"], ["acts"]) or (len(seg) == 3 and seg[0] == "spaces")):
            if quiet_route(self, method, seg, q, self.body() if method in ("POST", "PUT") else b""):
                return
        if method == "GET":
            if seg == ["network"] and QUIET[0]:
                return self.send(200, network_view())
            if seg == ["hello"]:
                return self.send(200, {"api": 1, "tower": "fake", "device": dev, "voice": "af_bella", "phone_is_voice": any(v for _, v in SUBS), "audio_route": ROUTE.get(dev["id"], "phone"),
                                       **({"features": ["quiet", "acts", "pairing", "scores", "validation", "impact", "releases", "scoring", "resolve"]} if QUIET[0] else {})})
            if seg == ["device", "audio"]:
                return self.send(200, {"route": ROUTE.get(dev["id"], "phone")})
            if seg == ["audio"]:
                return self.send(200, {"clips": []})
            if seg == ["state"]:
                return self.send(200, STATE)
            if seg == ["agents"]:
                ag = [{"address": a["address"], "account": a.get("account"), "machine": "vps" if "/" in a["address"] else "this mac", "name": a["name"],
                       "spoken": a["name"], "agent": a["app"], "status": a["status"], "doing": "Waiting for approval" if a["status"] == "blocked" else None,
                       "title": a["name"], "folder": "/work/" + a["name"], "where": {"space": "x"}} for a in STATE["agents"]]
                return self.send(200, {"agents": ag, "unreachable": []})
            if seg == ["spaces"]:
                return self.send(200, spaces())
            if seg == ["jobs"]:
                return self.send(200, {"jobs": JOBS})
            if seg == ["history"]:
                before = int(q.get("before_ms", 2**62))
                lim = int(q.get("limit", 100))
                sp = q.get("space")
                return self.send(200, {"entries": [e for e in HISTORY if e["at"] < before and (not sp or (e.get("space") or "").lower() == sp.lower())][-lim:]})
            if seg == ["chat"]:
                t = thread()
                if QUIET[0] and q.get("space"):
                    t = [m for m in t if m.get("space") == q["space"] and m["kind"] in ("request", "answer", "receipt")]
                elif QUIET[0] and q.get("main") == "1":
                    t = [m for m in t if not (m.get("space") and m["kind"] in ("request", "answer"))]
                b = q.get("before")
                if b:
                    at = next((m["at"] for m in t if m["id"] == b), None)
                    t = [m for m in t if at is not None and m["at"] < at]
                lim = int(q.get("limit", 50))
                return self.send(200, {"messages": t[-lim:], "more": len(t) > lim})
            if seg == ["answered"]:
                rows = [{"at": e["at"], "session": e.get("session"), "name": e.get("name"), "space": e.get("space"), "text": e["text"]}
                        for e in reversed(HISTORY) if e.get("kind") == "answered" and e.get("status") == "auto"]
                return self.send(200, {"answered": rows[:50], "scoring": {"low": 0.6, "medium": 0.85, "learn": True}, "preset": "balanced"})
            if seg == ["accounts"]:
                return self.send(200, {"default": "main", "accounts": [{"name": "main", "email": "main@example.com"}, {"name": "studio", "email": "studio@example.com"}]})
            if seg == ["screenshots"]:
                s = q.get("session")
                return self.send(200, {"screenshots": [x for x in SHOTS if not s or x["session"] == s]})
            if len(seg) == 2 and seg[0] == "screenshots":
                pic = SHOT_PICS.get(seg[1])
                return self.send(200, ctype="image/png", body=pic) if pic else self.err(404, "no_screenshot", "gone")
            if len(seg) == 3 and seg[0] == "attachments":
                return self.send(200, ctype="image/png", body=ATTACHMENT) if seg[2].endswith(".png") else self.err(415, "not_an_image", "not a picture")
            if len(seg) == 3 and seg[0] == "sessions" and seg[2] == "screen":
                return self.send(200, {"address": seg[1], "screen": SCREEN if seg[1] == "t3" else f"$ # {seg[1]} at {time.strftime('%H:%M:%S')}\n"})
            if len(seg) == 2 and seg[0] == "audio":
                time.sleep(AUDIO_DELAY_MS / 1000)
                wav = CLIPS.get(seg[1])
                return self.send(200, ctype="audio/wav", body=wav) if wav else self.err(404, "no_clip", "gone")
            if seg == ["events"]:
                return self.events(dev, q.get("voice") == "1")
        if method == "POST":
            b = self.body()
            if seg == ["ask"]:
                ctype = self.headers.get("Content-Type", "")
                space = None
                if ctype.startswith("multipart/"):
                    t, files = multipart(b, ctype)
                    paths = [f"/tower/attachments/{now()}-phone/{i + 1}-{n}" for i, (n, _) in enumerate(files)]
                    m = re.search(rb'name="space"\r\n\r\n([^\r]*)', b)
                    space = m.group(1).decode() if m else None
                else:
                    d = json.loads(b)
                    t, paths, space = d["text"], [], d.get("space")
                if space:
                    print(f"ask for the {space} tower: {t!r}", flush=True)
                threading.Thread(target=reply_to, args=(t, paths, space), daemon=True).start()
                return self.send(202, {"sent": t, "attachments": paths})
            if len(seg) == 3 and seg[0] == "agents" and seg[2] == "answer":
                d = json.loads(b)
                for a in STATE["agents"]:
                    if a["address"] == seg[1]:
                        a["status"] = "working"
                set_state()
                add_history({"at": now(), "kind": "request", "text": f"[voice] {'Approve' if d['decision'] == 'approve' else 'Refuse'} what {seg[1]} is asking for. {d.get('note', '')}".strip()})
                return self.send(202, {})
            if seg == ["focus"]:
                FOCUS[0] = json.loads(b).get("space")
                return self.send(200, {"focus": FOCUS[0]})
            if len(seg) == 3 and seg[0] == "sessions" and seg[2] == "show":
                print(f"show {seg[1]} in Herdr", flush=True)
                return self.send(200, {"shown": seg[1]})
            if seg == ["hush"]:
                HUSHED[0] = True
                publish("hush", {}, voice_only=True)
                set_state(phase="idle", speaking=False)
                return self.send(200, {"ok": True})
            if seg == ["mute"]:
                # The tower-wide mute: stops talking now and says nothing, anywhere, until unmuted.
                on = bool(json.loads(b or b"{}").get("muted"))
                if on:
                    HUSHED[0] = True
                    publish("hush", {}, voice_only=True)
                    set_state(muted=True, phase="idle", speaking=False)
                else:
                    set_state(muted=False)
                print(f"muted: {on}", flush=True)
                return self.send(200, {"muted": on})
            if seg == ["mode"]:
                set_state(mode=json.loads(b)["mode"])
                return self.send(200, {"mode": STATE["mode"]})
            if seg == ["voice"] and q.get("space") and QUIET[0] and not any(m["name"].lower() == q["space"].lower() for m in MISSIONS):
                return self.err(404, "no_space", f"no space called \"{q['space']}\"")
            if seg in (["voice"], ["transcribe"]):
                if b[:4] != b"RIFF" and not self.headers.get("Content-Type", "").startswith("multipart/"):
                    return self.err(415, "bad_audio", "send audio/wav")
                secs = max(0.0, (len(b) - 44) / 32000)
                heard = whisper(b) if b[:4] == b"RIFF" else None
                if heard is None:
                    heard = f"a {secs:.1f} second take"
                if seg == ["transcribe"] or q.get("send") == "0":
                    return self.send(200, {"heard": heard, "sent": False})
                sp = q.get("space")
                set_state(heard=heard, heard_ms=now())
                threading.Thread(target=reply_to, args=(heard, (), sp), daemon=True).start()
                return self.send(200, {"heard": heard, "sent": True, **({"space": sp} if sp else {})})
        if (method, seg) == ("PUT", ["device", "audio"]):
            r = json.loads(self.body() or b"{}").get("route")
            if r not in ("phone", "mac"):
                return self.err(400, "bad_route", "route is phone or mac")
            ROUTE[dev["id"]] = r
            return self.send(200, {"route": r})
        if method in ("PATCH", "PUT") and seg == ["device"] and QUIET[0]:
            name = (json.loads(self.body() or b"{}").get("name") or "").strip()
            if not name:
                return self.err(400, "bad_name", "a name is needed")
            dev["name"] = name
            save_tokens()
            print(f"renamed {dev['id']}: {name}", flush=True)
            return self.send(200, {"device": {"id": dev["id"], "name": name}})
        if (method, seg) == ("DELETE", ["device"]):
            for t, d in list(TOKENS.items()):
                if d is dev:
                    del TOKENS[t]
                    save_tokens()
            return self.send(200, {"revoked": dev["id"]})
        return self.err(404, "not_found", f"no {method} {u.path}")

    def events(self, dev, voice):
        q = queue.Queue()
        with LOCK:
            SUBS.append((q, voice))
        if voice:
            STATE["phone"] = dev["name"]
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        n = 0

        def out(ev, data):
            nonlocal n
            n += 1
            self.wfile.write(f"id: {n}\nevent: {ev}\ndata: {json.dumps(data)}\n\n".encode())
            self.wfile.flush()

        try:
            out("hello", {"api": 1, "device": dev["id"], "voice": voice, **({"features": ["quiet", "acts", "pairing", "scores", "validation", "impact", "releases", "scoring", "resolve"], **network_view()} if QUIET[0] else {})})
            out("state", STATE)
            if QUIET[0]:
                # Right after the first state: the whole open list (a muted space's marked), then the missions.
                out("decisions", d_event())
                out("missions", missions())
            last = time.time()
            while True:
                try:
                    out(*q.get(timeout=1))
                except queue.Empty:
                    pass
                if time.time() - last > 10:
                    self.wfile.write(b": ping\n\n")
                    self.wfile.flush()
                    last = time.time()
        except (BrokenPipeError, ConnectionResetError, ssl.SSLError, OSError):
            pass
        finally:
            with LOCK:
                SUBS[:] = [s for s in SUBS if s[0] is not q]
            print(f"stream closed ({'voice' if voice else 'panel'})", flush=True)
        self.close_connection = True

    def do_GET(self):
        self.route("GET")

    def do_POST(self):
        self.route("POST")

    def do_DELETE(self):
        self.route("DELETE")

    def do_PUT(self):
        self.route("PUT")

    def do_PATCH(self):
        self.route("PATCH")


def cert():
    os.makedirs(CERT_DIR, exist_ok=True)
    crt, key = os.path.join(CERT_DIR, "cert.pem"), os.path.join(CERT_DIR, "key.pem")
    if not os.path.exists(crt):
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
                        "-keyout", key, "-out", crt, "-days", "3650", "-subj", "/CN=herder-tower"], check=True, capture_output=True)
    der = ssl.PEM_cert_to_DER_cert(open(crt).read())
    return crt, key, hashlib.sha256(der).hexdigest()


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=7899)
    ap.add_argument("--link-host", default="10.0.2.2", help="the address the phone should use (10.0.2.2 = this Mac, from the emulator)")
    ap.add_argument("--hosts", default="", help="every address, as the Tailscale-era link: lan:<ip>:<port>,tailscale:<ip>:<port> (e.g. a LAN that isn't there, then 10.0.2.2 as the tailnet)")
    ap.add_argument("--dns", default="", help="the MagicDNS name to put in the link and the state")
    ap.add_argument("--legacy", action="store_true", help="a tower from before the Quiet Tower: no decisions, missions, thread, setups, launch or tell (404), the shop's made-up data")
    a = ap.parse_args()
    QUIET[0] = not a.legacy
    if QUIET[0]:
        quiet_world()
    crt, key, FP = cert()
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(crt, key)
    load_tokens()
    # On connect the app asks for a dozen things at once: a backlog of 5 (the default) drops some of them.
    ThreadingHTTPServer.request_queue_size = 128
    srv = ThreadingHTTPServer((a.host, a.port), H)
    srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
    LINK_HOST[:] = [a.link_host, a.port]
    link = f"herdertower://pair?h={a.link_host}&p={a.port}&c={CODE}&fp={FP}"
    if a.hosts:
        # As the tower on its tower-tailscale branch: h/p the first address, then hosts= and dns= (docs/mobile-api.md).
        first = a.hosts.split(",")[0].split(":")
        link = f"herdertower://pair?h={first[1]}&p={first[2]}&c={CODE}&fp={FP}&hosts={a.hosts}" + (f"&dns={a.dns}" if a.dns else "")
        hs = []
        for e in a.hosts.split(","):
            kind, ip, port = e.split(":")
            h = {"kind": kind, "host": ip, "port": int(port)}
            if kind == "tailscale" and a.dns:
                h["dns_name"] = a.dns
            hs.append(h)
        ts = next((h for h in hs if h["kind"] == "tailscale"), None)
        STATE["lan_hosts"] = hs
        STATE["tailscale"] = {"installed": True, "running": ts is not None, "state": "running" if ts else "stopped", "ip": ts and ts["host"], "dns_name": a.dns or None}
    # FAKE_QUESTIONS=0: no question sets come up (the queue stays the design's three decisions).
    if os.environ.get("FAKE_QUESTIONS", "1") != "0":
        threading.Thread(target=questions_life, daemon=True).start()
    if not QUIET[0]:
        threading.Thread(target=pr_life, daemon=True).start()
    if os.environ.get("FAKE_CI_FIXED_S"):
        threading.Thread(target=ci_fixed, args=(float(os.environ["FAKE_CI_FIXED_S"]),), daemon=True).start()
    print(f"fake tower on https://{a.host}:{a.port}\ncode {CODE}\nfingerprint {' '.join(FP[i:i+4] for i in range(0, 64, 4))}\nLINK {link}", flush=True)
    srv.serve_forever()
