#!/usr/bin/env python3
"""Secret scan (Phase 5.2, threat model A-04).

  tools/secret-scan.py repo          # every file git tracks
  tools/secret-scan.py apk FILE.apk  # every file inside a built APK (dex, resources, assets)
  tools/secret-scan.py self-test     # proves both modes catch a planted key

Exits 1 on a finding. Findings print the file, the line (repo mode) and the rule, never the matched value.
The APK must also never contain the Claude API host: the app talks to SmartCart's backend only (D-019).
No third-party code: Python's standard library only.
"""
import os
import re
import subprocess
import sys
import tempfile
import zipfile

RULES = [
    ("anthropic-key", re.compile(rb"sk-ant-[A-Za-z0-9_\-]{20,}")),
    ("private-key", re.compile(rb"-----BEGIN (?:RSA |EC |DSA |OPENSSH |PGP )?PRIVATE KEY( BLOCK)?-----")),
    ("aws-access-key", re.compile(rb"\b(?:AKIA|ASIA)[0-9A-Z]{16}\b")),
    ("github-token", re.compile(rb"\bgh[pousr]_[A-Za-z0-9]{36,}\b")),
    ("google-api-key", re.compile(rb"\bAIza[0-9A-Za-z_\-]{35}\b")),
    ("slack-token", re.compile(rb"\bxox[baprs]-[A-Za-z0-9-]{10,}\b")),
    ("stripe-live-key", re.compile(rb"\b(?:sk|rk)_live_[A-Za-z0-9]{20,}\b")),
    ("assigned-secret", re.compile(rb"(?i)\b(?:api[_-]?key|secret|access[_-]?token|auth[_-]?token|password)\b[\"']?\s*[:=]\s*[\"'][A-Za-z0-9/+_\-]{32,}[\"']")),
]
APK_ONLY = [
    ("claude-endpoint-in-app", re.compile(rb"api\.anthropic\.com")),
    ("claude-key-variable-in-app", re.compile(rb"ANTHROPIC_API_KEY")),
]
SKIP_DIRS = ("node_modules/",)
# Files whose job is to describe the patterns above.
SKIP_FILES = {"tools/secret-scan.py"}


def scan_bytes(name, data, rules, report_lines=True):
    found = []
    for rule, rx in rules:
        for m in rx.finditer(data):
            line = data.count(b"\n", 0, m.start()) + 1
            found.append(f"{name}:{line}: {rule}" if report_lines else f"{name}: {rule}")
    return found


def scan_repo(root):
    files = subprocess.run(["git", "ls-files", "-z"], cwd=root, capture_output=True, check=True).stdout.split(b"\0")
    found = []
    for f in (x.decode() for x in files if x):
        if f in SKIP_FILES or f.startswith(SKIP_DIRS):
            continue
        path = os.path.join(root, f)
        if not os.path.isfile(path) or os.path.getsize(path) > 5_000_000:
            continue
        with open(path, "rb") as fh:
            found += scan_bytes(f, fh.read(), RULES)
    return found


def scan_apk(apk):
    found = []
    with zipfile.ZipFile(apk) as z:
        for info in z.infolist():
            if info.is_dir():
                continue
            found += scan_bytes(f"{os.path.basename(apk)}!{info.filename}", z.read(info), RULES + APK_ONLY, report_lines=False)
    return found


def self_test():
    # Built at run time so no key-shaped string ever sits in the repository.
    fake = b"sk-ant-" + b"api03-" + os.urandom(24).hex().encode()
    with tempfile.TemporaryDirectory() as d:
        subprocess.run(["git", "init", "-q", d], check=True)
        with open(os.path.join(d, "Config.kt"), "wb") as fh:
            fh.write(b'val key = "' + fake + b'"\n')
        with open(os.path.join(d, "clean.kt"), "wb") as fh:
            fh.write(b'val key = System.getenv("X")\n')
        subprocess.run(["git", "add", "."], cwd=d, check=True)
        repo = scan_repo(d)
        apk = os.path.join(d, "app.apk")
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("classes.dex", b"\x00dex\x00https://api.anthropic.com/v1/messages\x00")
            z.writestr("assets/clean.json", b"{}")
        apk_found = scan_apk(apk)
    ok = repo == ["Config.kt:1: anthropic-key"] and apk_found == ["app.apk!classes.dex: claude-endpoint-in-app"]
    print("self-test:", "passed" if ok else f"FAILED repo={repo} apk={apk_found}")
    return 0 if ok else 1


def main(argv):
    if len(argv) < 2 or argv[1] not in ("repo", "apk", "self-test"):
        print(__doc__)
        return 2
    if argv[1] == "self-test":
        return self_test()
    if argv[1] == "repo":
        root = subprocess.run(["git", "rev-parse", "--show-toplevel"], capture_output=True, check=True, text=True).stdout.strip()
        found, what = scan_repo(root), "repository"
    else:
        found, what = scan_apk(argv[2]), argv[2]
    for f in found:
        print("SECRET?", f)
    print(f"secret scan of {what}: {len(found)} finding(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
