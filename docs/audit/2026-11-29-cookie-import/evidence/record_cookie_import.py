import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parent
repo = Path("F:/qtMusic/astral")
logs = root / "logs/account-editor"
own_logs = root / "logs/cookie-import"
audit = repo / "docs/audit/2026-11-29-cookie-import"
evidence_dir = audit / "evidence"
evidence_dir.mkdir(parents=True, exist_ok=True)
backend_inputs = json.loads((logs / "cookie-import-green-package-inputs.json").read_text(encoding="utf-8"))
for entry in backend_inputs:
    assert hashlib.sha256((repo / entry["path"]).read_bytes()).hexdigest() == entry["sha256"], entry["path"]
frontend_inputs = json.loads((root / "frontend-ui-inputs.json").read_text(encoding="utf-8"))
for entry in frontend_inputs:
    assert hashlib.sha256((repo / "astral-front" / entry["path"]).read_bytes()).hexdigest() == entry["source"], entry["path"]
tests = {}
for report in sorted((logs / "cookie-import-green-package-reports").glob("TEST-*.xml")):
    attributes = ET.parse(report).getroot().attrib
    tests[attributes["name"]] = {key: int(attributes.get(key, 0)) for key in ("tests", "failures", "errors", "skipped")}
assert tests and all(row["failures"] + row["errors"] + row["skipped"] == 0 for row in tests.values())
front_log = (logs / "cookie-import-final-tests.log").read_text(encoding="utf-8")
front_count = int(re.search(r"tests (\d+)\b", front_log).group(1))
assert re.search(rf"pass {front_count}\b", front_log) and re.search(r"fail 0\b", front_log)
assert re.search(r"skipped 0\b", front_log)
for phase in ("lint", "format", "types", "tests", "build"):
    assert (logs / f"cookie-import-final-{phase}.exit").read_text() == "0", phase
assert (logs / "cookie-import-green-package.exit").read_text() == "0"
assert (own_logs / "check-java.exit").read_text().strip() == "0"
http = json.loads((own_logs / "green-http.json").read_text(encoding="utf-8"))
assert http["status"] == "PASS"
artifact = json.loads((root / "backend-ui-artifact.json").read_text(encoding="utf-8"))
assert hashlib.sha256(Path(artifact["jar"]).read_bytes()).hexdigest() == artifact["sha256"]
sources = []
for candidate in logs.glob("cookie-import-*"):
    sources.extend(candidate.rglob("*") if candidate.is_dir() else [candidate])
sources.extend(own_logs.rglob("*"))
sources.extend(root / filename for filename in ("verify_cookie_import_http.cjs", "record_cookie_import.py", "verify_account_editor.py", "frontend-ui-inputs.json", "backend-ui-artifact.json"))
manifest = []
for source in sorted(item for item in sources if item.is_file()):
    relative = source.relative_to(root)
    destination = evidence_dir / relative
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, destination)
    manifest.append({"path": destination.relative_to(audit).as_posix(), "sha256": hashlib.sha256(destination.read_bytes()).hexdigest()})
receipt = {
    "date": "2026-11-29",
    "head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip(),
    "uncommittedInputsIncluded": True,
    "backend": {"suites": tests, "inputs": len(backend_inputs), "artifact": artifact},
    "frontend": {"tests": front_count, "failed": 0, "skipped": 0, "inputs": len(frontend_inputs)},
    "http": http,
    "browser": json.loads((own_logs / "browser.json").read_text(encoding="utf-8")),
    "services": json.loads((own_logs / "services.json").read_text(encoding="utf-8-sig")),
    "limitations": ["AnyRouter/Linux DO login and check-in not executed", "Actual third-party session validity not verified", "Dispatcher remains disabled"],
    "evidence": manifest,
}
(audit / "verification.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2), encoding="utf-8")
print(json.dumps({"backendTests": sum(row["tests"] for row in tests.values()), "frontendTests": front_count, "evidenceFiles": len(manifest)}))
