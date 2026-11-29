import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import urllib.request
import xml.etree.ElementTree as element_tree
from datetime import datetime, timezone, timedelta


ROOT = Path(__file__).resolve().parent
REPO = Path("F:/qtMusic/astral")
LOGS = ROOT / "logs/hysteria2"
DESTINATION = REPO / "docs/audit/2026-11-29-proxy-recovery"
EVIDENCE = DESTINATION / "evidence"
STAGE = Path("C:/Users/canace/AppData/LocalLow/AstralCheckin-20261128/frontend-ui")
EVIDENCE.mkdir(parents=True, exist_ok=True)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


backend_inputs = read_json(ROOT / "backend-ui-inputs.json")
frontend_inputs = read_json(ROOT / "frontend-ui-inputs.json")
for entry in backend_inputs:
    assert digest(REPO / entry["path"]) == entry["sha256"], entry["path"]
for entry in frontend_inputs:
    assert digest(REPO / "astral-front" / entry["path"]) == entry["source"], entry["path"]
    assert digest(STAGE / entry["path"]) == entry["staged"], entry["path"]
artifact = read_json(ROOT / "backend-ui-artifact.json")
assert digest(Path(artifact["jar"])) == artifact["sha256"]
for name in ("package", "check-java-final", "lint", "format", "types", "frontend-tests", "build"):
    assert int((LOGS / f"{name}.exit").read_text().strip()) == 0, name

package_log = (LOGS / "package.log").read_text(encoding="utf-8")
assert "[INFO] BUILD SUCCESS" in package_log
classes = re.findall(
    r"Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+),.* -- in ([\w.]+)",
    package_log,
)
command = read_json(LOGS / "package.command.json")
selected = next(value.removeprefix("-Dtest=") for value in command if value.startswith("-Dtest=")).split(",")
assert {name.rsplit(".", 1)[1] for *counts, name in classes} == set(selected)
assert len(classes) == len(selected)
results = []
for total, failures, errors, skipped, name in classes:
    module = "astral-server" if name.startswith("com.astral.server") else "astral-plugin"
    report = REPO / module / "target/surefire-reports" / f"TEST-{name}.xml"
    suite = element_tree.parse(report).getroot()
    expected = {"tests": int(total), "failures": int(failures), "errors": int(errors), "skipped": int(skipped)}
    for field, value in expected.items():
        assert int(suite.attrib[field]) == value, name
    assert not any(expected[field] for field in ("failures", "errors", "skipped"))
    results.append({"class": name, **expected})
    shutil.copy2(report, EVIDENCE / report.name)
frontend_log = (LOGS / "frontend-tests.log").read_text(encoding="utf-8")
frontend = {
    field: int(re.search(rf"^# {field} (\d+)$", frontend_log, re.MULTILINE).group(1))
    for field in ("tests", "pass", "fail", "cancelled", "skipped")
}
assert frontend["tests"] == frontend["pass"]
assert not any(frontend[field] for field in ("fail", "cancelled", "skipped"))
http = read_json(LOGS / "http.json")
cleanup = read_json(LOGS / "cleanup.json")
browser = read_json(LOGS / "browser.json")
old_cleanup = read_json(ROOT / "logs/subscription-failure/cleanup.json")
assert http["status"] == cleanup["status"] == old_cleanup["status"] == "PASS"
assert browser["desktop"] == "PASS"
with urllib.request.urlopen("http://127.0.0.1:27000/actuator/health/readiness", timeout=5) as response:
    readiness = json.load(response)
assert readiness["status"] == "UP"
with urllib.request.urlopen("http://127.0.0.1:3000/login", timeout=5) as response:
    assert response.status == 200
    assert "Astral" in response.read().decode("utf-8")

for source in (
    ROOT / "backend-ui-inputs.json",
    ROOT / "backend-ui-artifact.json",
    ROOT / "frontend-ui-inputs.json",
    ROOT / "verify_hysteria.py",
    ROOT / "verify_hysteria_http.cjs",
    Path(__file__),
):
    shutil.copy2(source, EVIDENCE / source.name)
for source in LOGS.iterdir():
    if source.is_file() and source.suffix in {".json", ".exit", ".log"}:
        shutil.copy2(source, EVIDENCE / source.name)
recovery = EVIDENCE / "recovery"
recovery.mkdir(exist_ok=True)
for source in (ROOT / "logs/subscription-recovery").iterdir():
    if source.is_file() and source.suffix in {".json", ".exit", ".log"}:
        shutil.copy2(source, recovery / source.name)
shutil.copy2(ROOT / "logs/subscription-failure/cleanup.json", recovery / "fixture-cleanup.json")

processes = read_json(ROOT / "processes.json")
assert str(artifact["jar"]) in processes["backend"]["arguments"]
report = {
    "recordedAt": datetime.now(timezone(timedelta(hours=8))).isoformat(),
    "head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip(),
    "includesUncommittedChanges": True,
    "commitCreated": False,
    "subagentsUsed": False,
    "backendInputCount": len(backend_inputs),
    "frontendInputCount": len(frontend_inputs),
    "sourceAndStagedInputHashesRechecked": True,
    "backendArtifact": artifact,
    "frontendBuildId": (STAGE / ".next/BUILD_ID").read_text().strip(),
    "backend": {
        "status": "PASS",
        "tests": sum(result["tests"] for result in results),
        "suites": results,
        "readiness": readiness,
        "fullReactorTests": "NOT_RUN",
    },
    "frontend": {"status": "PASS", **frontend, "productionBuild": "PASS"},
    "static": {
        "eslint": "PASS",
        "prettier": "PASS",
        "typescript": "PASS",
        "spotlessAffectedJavaFiles": "PASS",
        "checkstyle": "NOT_RUN",
        "spotbugs": "NOT_RUN",
        "warnings": [
            "Maven/JDK native-access and deprecated Unsafe warnings remain in the logs.",
            "Next.js reports the existing custom Cache-Control header configuration.",
        ],
    },
    "http": http,
    "browser": browser,
    "cleanup": {"hysteria2": cleanup, "earlierSubscriptionFixture": old_cleanup},
    "services": {name: processes[name] for name in ("backend", "frontend")},
    "listeners": read_json(LOGS / "services.json"),
    "testPostgres": {
        "port": 29685,
        "stopped": True,
        "dataPreserved": True,
        "ownership": read_json(LOGS / "test-postgres-stopped.json"),
    },
    "xray": {
        "version": "26.11.9",
        "path": "F:/qtMusic/local/xray-v26.11.9/xray.exe",
        "sha256": digest(Path("F:/qtMusic/local/xray-v26.11.9/xray.exe")),
    },
    "boundaries": [
        "Real user subscription, user node health and external tasks were not requested.",
        "Dispatcher remains disabled.",
        "Hysteria2 QUIC/TLS and optional Salamander run against a local real Xray fixture.",
        "IPv4/IPv6 target and fallback behavior use controlled local fixtures, not a public IPv6 route.",
        "Port hopping and bandwidth options passed core configuration validation; no live hopping or throughput claim.",
        "Narrow viewport validation blocked by browser capability timeouts.",
        "Earlier recovery batches are preserved separately and not added to final test counts.",
        "The earlier Qt source release publishing issue is not closed by this work.",
    ],
}
(DESTINATION / "verification.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
files = [
    {"path": path.relative_to(DESTINATION).as_posix(), "sha256": digest(path), "bytes": path.stat().st_size}
    for path in sorted(EVIDENCE.rglob("*")) if path.is_file()
]
(DESTINATION / "evidence-manifest.json").write_text(json.dumps(files, indent=2) + "\n", encoding="utf-8")
print(json.dumps({
    "status": "PASS",
    "backendTests": report["backend"]["tests"],
    "frontendTests": frontend["pass"],
    "evidenceFiles": len(files),
    "backendSha256": artifact["sha256"],
}))
