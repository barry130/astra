import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
REPO = Path("F:/qtMusic/astral")
LOGS = ROOT / "logs/vless-ech"
AUDIT = REPO / "docs/audit/2026-11-29-vless-ech"
EVIDENCE = AUDIT / "evidence"
EVIDENCE.mkdir(parents=True, exist_ok=True)
for item in LOGS.rglob("*"):
    if item.is_file() and item.name != "postgres.log":
        destination = EVIDENCE / item.relative_to(LOGS)
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(item, destination)
for name in ["jp-subscription-before-20261129", "jp-subscription-shape-20261129", "jp-subscription-after-20261129"]:
    shutil.copy2(ROOT / f"logs/vless-compat/{name}.json", EVIDENCE / f"{name}.json")
totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
suites = []
for report in sorted((EVIDENCE / "final-package-reports").glob("TEST-*.xml")):
    suite = ET.parse(report).getroot()
    counts = {key: int(suite.attrib[key]) for key in totals}
    for key in totals:
        totals[key] += counts[key]
    suites.append({"name": suite.attrib["name"], **counts})
assert totals["tests"] > 0 and all(totals[key] == 0 for key in ["failures", "errors", "skipped"])
for label in ["final-check", "final-package"]:
    assert (EVIDENCE / f"{label}.exit").read_text() == "0"
assert (EVIDENCE / "red.exit").read_text() != "0"
manifest = json.loads((ROOT / "backend-ui-inputs.json").read_text())
for entry in manifest:
    assert hashlib.sha256((REPO / entry["path"]).read_bytes()).hexdigest() == entry["sha256"], entry["path"]
artifact = json.loads((ROOT / "backend-ui-artifact.json").read_text())
assert hashlib.sha256(Path(artifact["jar"]).read_bytes()).hexdigest() == artifact["sha256"]
stage = Path("C:/Users/canace/AppData/LocalLow/AstralCheckin-20261128/frontend-ui")
frontend = json.loads((ROOT / "frontend-ui-inputs.json").read_text())
for entry in frontend:
    for base, key in [(REPO / "astral-front", "source"), (stage, "staged")]:
        assert hashlib.sha256((base / entry["path"]).read_bytes()).hexdigest() == entry[key], entry["path"]
shutil.copy2(ROOT / "frontend-ui-inputs.json", EVIDENCE / "frontend-inputs.json")
for name in ["verify_vless_ech.py", "verify_vless_ech_http.cjs", "record_vless_ech.py"]:
    shutil.copy2(ROOT / name, EVIDENCE / name)
http = json.loads((EVIDENCE / "http.json").read_text())
subscription = json.loads((EVIDENCE / "jp-subscription-http-20261129.json").read_text())
assert http["status"] == "PASS" and subscription["status"] == "PASS"
receipt = {
    "head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip(),
    "includesUncommittedChanges": True,
    "artifact": artifact,
    "backendInputs": len(manifest),
    "regression": {"status": "PASS", **totals, "suites": suites},
    "staticAndBuild": {"spotless": "PASS", "package": "PASS"},
    "subscription": subscription,
    "http": http,
    "frontend": {
        "status": "INHERITED", "sourceAndStagedInputHashesMatch": True, "inputs": len(frontend),
        "priorAudit": "../2026-11-29-site-editor/verification.json",
    },
    "browser": json.loads((EVIDENCE / "browser.json").read_text()),
    "services": json.loads((EVIDENCE / "services.json").read_text()),
    "notRun": ["Real proxy-node health checks", "Real subscription import", "Remote site tasks", "Full repository regression"],
}
receipt["evidence"] = [
    {"path": item.relative_to(AUDIT).as_posix(), "sha256": hashlib.sha256(item.read_bytes()).hexdigest()}
    for item in sorted(EVIDENCE.rglob("*")) if item.is_file()
]
(AUDIT / "verification.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2), encoding="utf-8")
print(json.dumps({"tests": totals, "backendInputs": len(manifest), "frontendInputs": len(frontend),
                  "evidenceFiles": len(receipt["evidence"])}, ensure_ascii=False))
