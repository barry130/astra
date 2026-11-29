import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
REPO = Path("F:/qtMusic/astral")
AUDIT = REPO / "docs/audit/2026-11-29-account-editor"
EVIDENCE = AUDIT / "evidence"
EVIDENCE.mkdir(parents=True, exist_ok=True)
logs = ROOT / "logs/account-editor"
tests = {}
for report in sorted((logs / "green-package-reports").glob("TEST-*.xml")):
    attributes = ET.parse(report).getroot().attrib
    tests[attributes["name"]] = {key: int(attributes.get(key, 0)) for key in ("tests", "failures", "errors", "skipped")}
assert sum(item["tests"] for item in tests.values()) == 48
assert all(item["failures"] + item["errors"] + item["skipped"] == 0 for item in tests.values())
frontend_log = (logs / "green-tests.log").read_text(encoding="utf-8")
assert re.search(r"tests 260\b", frontend_log)
assert re.search(r"pass 260\b", frontend_log)
assert re.search(r"fail 0\b", frontend_log)
assert re.search(r"skipped 0\b", frontend_log)
for phase in ("green-lint", "green-format", "green-types", "green-tests", "green-build", "green-check-java", "green-package"):
    assert (logs / f"{phase}.exit").read_text() == "0", phase
backend_inputs = json.loads((logs / "green-package-inputs.json").read_text(encoding="utf-8"))
for entry in backend_inputs:
    assert hashlib.sha256((REPO / entry["path"]).read_bytes()).hexdigest() == entry["sha256"], entry["path"]
front_inputs = json.loads((ROOT / "frontend-ui-inputs.json").read_text(encoding="utf-8"))
for entry in front_inputs:
    assert hashlib.sha256((REPO / "astral-front" / entry["path"]).read_bytes()).hexdigest() == entry["source"], entry["path"]
shutil.copy2(ROOT / "frontend-ui-inputs.json", logs / "frontend-inputs.json")
sources = [item for item in logs.rglob("*") if item.is_file()]
sources.extend(ROOT / "logs" / name for name in ("account-editor-front-red.log", "account-editor-postgres.log"))
sources.append(ROOT / "logs/site-editor/account-editor-red-focused-back.log")
for name in ("verify_account_editor.py", "verify_account_editor_http.cjs", "record_account_editor.py"):
    sources.append(ROOT / name)
manifest = []
for source in sources:
    relative = source.relative_to(logs) if source.is_relative_to(logs) else Path("context") / source.name
    destination = EVIDENCE / relative
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, destination)
    manifest.append({"path": destination.relative_to(AUDIT).as_posix(), "sha256": hashlib.sha256(destination.read_bytes()).hexdigest()})
head = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip()
status = subprocess.check_output(["git", "status", "--porcelain"], cwd=REPO, text=True)
artifact = json.loads((logs / "artifact.json").read_text(encoding="utf-8"))
assert hashlib.sha256(Path(artifact["jar"]).read_bytes()).hexdigest() == artifact["sha256"]
receipt = {
    "date": "2026-11-29", "head": head, "uncommittedInputsIncluded": True,
    "gitStatusSha256": hashlib.sha256(status.encode()).hexdigest(),
    "backend": {"status": "PASS", "suites": tests, "artifact": artifact},
    "frontend": {"status": "PASS", "tests": 260, "failed": 0, "skipped": 0, "newAccountEditorTests": 7, "inputs": len(front_inputs)},
    "http": json.loads((logs / "http.json").read_text(encoding="utf-8")),
    "browser": json.loads((logs / "browser.json").read_text(encoding="utf-8")),
    "services": json.loads((logs / "services.json").read_text(encoding="utf-8-sig")),
    "limitations": ["AnyRouter/Linux DO authentication and check-in not run", "AnyRouter workflow unpublished", "Mobile browser not tested", "Dispatcher remains disabled"],
    "evidence": manifest,
}
(AUDIT / "verification.json").write_text(json.dumps(receipt, indent=2, ensure_ascii=False), encoding="utf-8")
print(json.dumps({"backendTests": 48, "frontendTests": 260, "evidenceFiles": len(manifest), "status": "PASS"}))
