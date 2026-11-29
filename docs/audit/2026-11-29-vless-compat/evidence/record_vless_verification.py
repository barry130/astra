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
LOGS = ROOT / "logs/vless-compat"
DESTINATION = REPO / "docs/audit/2026-11-29-vless-compat"
EVIDENCE = DESTINATION / "evidence"
PREVIOUS = REPO / "docs/audit/2026-11-29-proxy-recovery"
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
assert digest(ROOT / "frontend-ui-inputs.json") == digest(PREVIOUS / "evidence/frontend-ui-inputs.json")
previous = read_json(PREVIOUS / "verification.json")
assert (STAGE / ".next/BUILD_ID").read_text().strip() == previous["frontendBuildId"]
artifact = read_json(ROOT / "backend-ui-artifact.json")
assert digest(Path(artifact["jar"])) == artifact["sha256"]
for name in ("package", "check"):
    assert int((LOGS / f"{name}.exit").read_text().strip()) == 0, name
assert int((LOGS / "red.exit").read_text().strip()) != 0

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
    report = REPO / "astral-plugin/target/surefire-reports" / f"TEST-{name}.xml"
    suite = element_tree.parse(report).getroot()
    expected = {"tests": int(total), "failures": int(failures), "errors": int(errors), "skipped": int(skipped)}
    for field, value in expected.items():
        assert int(suite.attrib[field]) == value, name
    assert not any(expected[field] for field in ("failures", "errors", "skipped"))
    results.append({"class": name, **expected})
    shutil.copy2(report, EVIDENCE / report.name)

before = read_json(LOGS / "before.json")
after = read_json(LOGS / "after.json")
assert before["nodes"] == after["nodes"] == after["supported"]
assert before["supported"] < after["supported"]
assert after["nodesImportedOrProbed"] == 0
http = read_json(LOGS / "http.json")
cleanup = read_json(LOGS / "cleanup.json")
browser = read_json(LOGS / "browser.json")
stopped = read_json(LOGS / "test-postgres-stopped.json")
assert http["status"] == cleanup["status"] == browser["status"] == stopped["status"] == "PASS"
assert stopped["stopped"] and stopped["dataPreserved"]
assert read_json(LOGS / "http-session.json")["status"] == "PASS"
assert read_json(LOGS / "cleanup-session.json")["status"] == "PASS"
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
    ROOT / "verify_vless_compat.py",
    ROOT / "verify_vless_http.cjs",
    Path(__file__),
):
    shutil.copy2(source, EVIDENCE / source.name)
for source in LOGS.iterdir():
    if source.is_file() and source.suffix in {".json", ".exit", ".log"}:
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
    "includesUncommittedChanges": True,
    "commitCreated": False,
    "subagentsUsed": False,
    "backendInputCount": len(backend_inputs),
    "frontendInputCount": len(frontend_inputs),
    "inputHashesRechecked": True,
    "backendArtifact": artifact,
    "backend": {
        "status": "PASS",
        "tests": sum(result["tests"] for result in results),
        "suites": results,
        "readiness": readiness,
        "fullReactorTests": "NOT_RUN",
    },
    "frontend": {
        "status": "INHERITED",
        "source": "../2026-11-29-proxy-recovery/verification.json",
        "inputManifestMatchesPrevious": True,
        "sourceAndStageHashesMatch": True,
        "buildId": previous["frontendBuildId"],
        "previousTests": previous["frontend"],
        "rerunThisTask": False,
    },
    "static": {
        "spotlessAffectedJavaFiles": "PASS",
        "checkstyle": "NOT_RUN",
        "spotbugs": "NOT_RUN",
    },
    "subscriptionDiagnosis": {
        "nodes": after["nodes"],
        "beforeSupported": before["supported"],
        "afterSupported": after["supported"],
        "vlessNodes": sum(item["count"] for item in after["vlessParameterShapes"]),
        "userSubscriptionReadOnly": True,
        "nodesImportedOrProbed": 0,
        "rawSubscriptionOrCredentialsRecorded": False,
    },
    "http": http,
    "browser": browser,
    "cleanup": cleanup,
    "services": {name: processes[name] for name in ("backend", "frontend", "postgres", "redis")},
    "listeners": listeners,
    "testPostgres": stopped,
    "xray": {
        "version": "26.11.9",
        "path": "F:/qtMusic/local/xray-v26.11.9/xray.exe",
        "sha256": digest(Path("F:/qtMusic/local/xray-v26.11.9/xray.exe")),
    },
    "boundaries": [
        "The user's subscription was downloaded read-only for diagnosis; actual nodes were not imported or probed.",
        "Parsing compatibility does not prove remote-node health or connectivity.",
        "TCP, WebSocket and gRPC round trips use local real Xray fixtures; Reality/Vision use core configuration validation.",
        "Dispatcher remains disabled. No external website task was run.",
        "Frontend checks are inherited from identical inputs; no frontend files changed in this task.",
        "Only this task's disabled synthetic node and group were archived.",
        "The dedicated test PostgreSQL was stopped normally; its data and the preview services were preserved.",
        "The earlier Qt source-release publishing issue is not closed by this work.",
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
    "subscriptionBefore": before["supported"],
    "subscriptionAfter": after["supported"],
    "evidenceFiles": len(files),
    "backendSha256": artifact["sha256"],
}))
