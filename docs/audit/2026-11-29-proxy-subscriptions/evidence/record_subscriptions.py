import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import urllib.request
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
REPO = Path("F:/qtMusic/astral")
AUDIT = REPO / "docs/audit/2026-11-29-proxy-subscriptions"
EVIDENCE = AUDIT / "evidence"
EVIDENCE.mkdir(parents=True, exist_ok=True)
LOGS = ROOT / "logs/subscriptions"
artifact = json.loads((ROOT / "backend-ui-artifact.json").read_text(encoding="utf-8"))
assert hashlib.sha256(Path(artifact["jar"]).read_bytes()).hexdigest() == artifact["sha256"]
backend_inputs = json.loads((ROOT / "backend-ui-inputs.json").read_text(encoding="utf-8"))
for item in backend_inputs:
    assert hashlib.sha256((REPO / item["path"]).read_bytes()).hexdigest() == item["sha256"], item["path"]
frontend_inputs = json.loads((ROOT / "frontend-ui-inputs.json").read_text(encoding="utf-8"))
for item in frontend_inputs:
    assert hashlib.sha256((REPO / "astral-front" / item["path"]).read_bytes()).hexdigest() == item["source"], item["path"]
    assert item["source"] == item["staged"]
for name in ["final-package", "lint", "format", "types", "frontend-tests", "build"]:
    assert (LOGS / f"{name}.exit").read_text() == "0", name
assert "BUILD SUCCESS" in (LOGS / "spotless-check.log").read_text(encoding="utf-8")
frontend_log = (LOGS / "frontend-tests.log").read_text(encoding="utf-8")
assert "# fail 0" in frontend_log and "# skipped 0" in frontend_log
frontend_tests = int(re.search(r"^# tests (\d+)$", frontend_log, re.M)[1])
classes = {
    "astral-plugin": [
        "com.astral.checkin.CheckinSubscriptionDownloaderTest",
        "com.astral.checkin.proxy.CheckinProxyPostgresTest",
        "com.astral.checkin.proxy.ProxyProtocolsTest",
        "com.astral.checkin.proxy.ProxySubscriptionParserTest",
        "com.astral.checkin.proxy.XrayTunnelTest",
    ],
    "astral-server": [
        "com.astral.server.migration.JobSchemaPersistenceTest",
        "com.astral.server.migration.JobCheckinSeedMigrationTest",
    ],
}
suites = []
for module, names in classes.items():
    for name in names:
        source = REPO / module / "target/surefire-reports" / f"TEST-{name}.xml"
        suite = ET.parse(source).getroot()
        result = {key: int(suite.attrib[key]) for key in ["tests", "failures", "errors", "skipped"]}
        assert all(result[key] == 0 for key in ["failures", "errors", "skipped"])
        suites.append({"class": name, **result})
        shutil.copy2(source, EVIDENCE / source.name)
for source in LOGS.iterdir():
    if source.is_file():
        shutil.copy2(source, EVIDENCE / source.name)
for name in ["backend-ui-inputs.json", "backend-ui-artifact.json", "frontend-ui-inputs.json"]:
    shutil.copy2(ROOT / name, EVIDENCE / name)
shutil.copy2(REPO / "astral-server/target/subscription-codegen/CheckinProxyGroup.java",
             EVIDENCE / "generated-CheckinProxyGroup.java")
for script in ["verify_subscriptions.py", "verify_subscriptions_http.cjs", "record_subscriptions.py"]:
    shutil.copy2(ROOT / script, EVIDENCE / script)
with urllib.request.urlopen("http://127.0.0.1:27000/actuator/health/readiness") as response:
    readiness = json.load(response)
assert readiness["status"] == "UP"
pages = {}
for name, url in [("admin", "http://127.0.0.1:3000/login"), ("blog", "http://127.0.0.1:3001/")]:
    try:
        with urllib.request.urlopen(url, timeout=5) as response:
            assert response.status == 200
            pages[name] = {"url": url, "status": response.status}
    except OSError:
        if name == "admin":
            raise
        pages[name] = {"url": url, "status": "NOT_RUNNING", "scope": "unchanged, outside subscription task"}
processes = json.loads((ROOT / "processes.json").read_text(encoding="utf-8"))
http = json.loads((LOGS / "http.json").read_text(encoding="utf-8"))
cleanup = json.loads((LOGS / "ui-cleanup.json").read_text(encoding="utf-8"))
assert http["status"] == cleanup["status"] == "PASS"
report = {
    "date": "2026-11-29", "repository": str(REPO),
    "head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip(),
    "includesUncommittedChanges": True,
    "backend": {"status": "PASS", "artifact": artifact, "suites": suites,
                "tests": sum(suite["tests"] for suite in suites), "readiness": readiness},
    "frontend": {"status": "PASS", "tests": frontend_tests, "lint": "PASS", "format": "PASS",
                 "types": "PASS", "productionBuild": "PASS"},
    "http": http, "fixtureCleanup": cleanup, "pages": pages,
    "browser": json.loads((LOGS / "browser.json").read_text(encoding="utf-8")),
    "processes": {name: {"pid": processes[name]["pid"], "directory": processes[name]["directory"],
                        "log": processes[name]["log"]}
                  for name in ["backend", "frontend"]},
    "limitations": [
        "Real third-party subscription endpoint was not supplied or contacted.",
        "HTTPS download behavior uses connector/DNS boundary fixtures; production download path preserves existing bounded transport.",
        "Full repository Maven regression was not run; targeted 7 classes are counted once.",
        "Narrow viewport screenshot was scaled by the browser surface; actual 375px viewport and dialog dimensions were checked.",
        "Subscriptions update manually, add and deduplicate; disappeared or edited nodes are not synchronized destructively.",
        "Latest-only preview per group expires after 10 minutes; no automatic background refresh.",
    ],
}
(AUDIT / "verification.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
manifest = [{"path": item.relative_to(AUDIT).as_posix(), "sha256": hashlib.sha256(item.read_bytes()).hexdigest(),
             "bytes": item.stat().st_size}
            for item in sorted(EVIDENCE.iterdir()) if item.is_file()]
(AUDIT / "evidence-manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
print(json.dumps({"backendTests": report["backend"]["tests"], "frontendTests": frontend_tests,
                  "evidenceFiles": len(manifest), "audit": str(AUDIT)}))
