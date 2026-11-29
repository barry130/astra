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
LOGS = ROOT / "logs/proxy-controls"
DESTINATION = REPO / "docs/audit/2026-11-29-proxy-controls"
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
for name in ("package", "check-java", "lint", "format", "types", "frontend-tests", "build"):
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
    reports = list(REPO.glob(f"astral-*/target/surefire-reports/TEST-{name}.xml"))
    assert len(reports) == 1, name
    report = reports[0]
    suite = element_tree.parse(report).getroot()
    expected = {"tests": int(total), "failures": int(failures), "errors": int(errors), "skipped": int(skipped)}
    for field, value in expected.items():
        assert int(suite.attrib[field]) == value, name
    assert not any(expected[field] for field in ("failures", "errors", "skipped"))
    results.append({"class": name, **expected})
    shutil.copy2(report, EVIDENCE / report.name)
front_log = (LOGS / "frontend-tests.log").read_text(encoding="utf-8")
front_counts = {field: int(re.search(rf"^# {field} (\d+)$", front_log, re.MULTILINE).group(1))
                for field in ("tests", "pass", "fail", "skipped", "cancelled")}
assert front_counts["tests"] == front_counts["pass"]
assert not any(front_counts[field] for field in ("fail", "skipped", "cancelled"))
http = read_json(LOGS / "http.json")
cleanup = read_json(LOGS / "cleanup.json")
browser = read_json(LOGS / "browser.json")
stopped = read_json(LOGS / "test-postgres-stopped.json")
assert http["status"] == cleanup["status"] == browser["status"] == stopped["status"] == "PASS"
assert stopped["stopped"] and stopped["dataPreserved"]
assert read_json(LOGS / "http-session.json")["status"] == "PASS"
with urllib.request.urlopen("http://127.0.0.1:27000/actuator/health/readiness", timeout=5) as response:
    readiness = json.load(response)
assert readiness["status"] == "UP"
with urllib.request.urlopen("http://127.0.0.1:3000/login", timeout=5) as response:
    assert response.status == 200
    assert "Astral" in response.read().decode("utf-8")
for source in (
    ROOT / "backend-ui-inputs.json", ROOT / "backend-ui-artifact.json", ROOT / "frontend-ui-inputs.json",
    ROOT / "verify_proxy_controls.py", ROOT / "verify_proxy_controls_http.cjs", Path(__file__),
):
    shutil.copy2(source, EVIDENCE / source.name)
for source in LOGS.iterdir():
    if source.is_file() and source.suffix in {".json", ".exit", ".log"}:
        shutil.copy2(source, EVIDENCE / source.name)
for source in (REPO / "astral-server/target/proxy-codegen").glob("*.java"):
    shutil.copy2(source, EVIDENCE / source.name)
processes = read_json(ROOT / "processes.json")
assert artifact["jar"] in processes["backend"]["arguments"]
listeners = read_json(LOGS / "services.json")
for name, port in (("backend", 27000), ("frontend", 3000), ("postgres", 5432), ("redis", 6379)):
    assert any(item["LocalPort"] == port and item["OwningProcess"] == processes[name]["pid"]
               for item in listeners), name
report = {
    "recordedAt": datetime.now(timezone(timedelta(hours=8))).isoformat(),
    "head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip(),
    "includesUncommittedChanges": True, "commitCreated": False, "subagentsUsed": False,
    "backendInputCount": len(backend_inputs), "frontendInputCount": len(frontend_inputs),
    "inputHashesRechecked": True, "backendArtifact": artifact,
    "backend": {
        "status": "PASS", "tests": sum(result["tests"] for result in results),
        "suites": results, "readiness": readiness, "fullReactorTests": "NOT_RUN",
        "schemaGenerationAndCatalog": "PASS", "migrationFreshAndUpgrade": "PASS",
        "restoreDeleteBothLockOrders": "PASS",
    },
    "frontend": {
        "status": "PASS", **front_counts,
        "buildId": (STAGE / ".next/BUILD_ID").read_text().strip(),
        "lint": "PASS", "format": "PASS", "types": "PASS", "build": "PASS",
    },
    "static": {"spotlessAffectedJavaFiles": "PASS", "checkstyle": "NOT_RUN", "spotbugs": "NOT_RUN"},
    "http": http, "browser": browser, "cleanup": cleanup,
    "services": {name: processes[name] for name in ("backend", "frontend", "postgres", "redis")},
    "listeners": listeners, "testPostgres": stopped,
    "boundaries": [
        "Only synthetic nodes were used for manual probes and restoration; user groups and subscriptions were not edited.",
        "Synthetic health target resolves to loopback and is rejected before the proxy connection.",
        "Dispatcher remains disabled. No external website task was run.",
        "Deletion is logical; archived records leave the current list but historical foreign keys remain valid.",
        "The new behavior does not prove the health or latency of real remote nodes.",
        "The earlier Qt source-release publishing issue is not closed by this work.",
        "The initial four frontend failures were incomplete pagination fixtures, not product failures.",
    ],
}
(DESTINATION / "verification.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
files = [
    {"path": path.relative_to(DESTINATION).as_posix(), "sha256": digest(path), "bytes": path.stat().st_size}
    for path in sorted(EVIDENCE.rglob("*")) if path.is_file()
]
(DESTINATION / "evidence-manifest.json").write_text(json.dumps(files, indent=2) + "\n", encoding="utf-8")
print(json.dumps({
    "status": "PASS", "backendTests": report["backend"]["tests"],
    "frontendTests": front_counts["tests"], "evidenceFiles": len(files),
    "backendSha256": artifact["sha256"],
}))
