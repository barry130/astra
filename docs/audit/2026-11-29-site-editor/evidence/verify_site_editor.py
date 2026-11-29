import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parent
REPO = Path("F:/qtMusic/astral")
STAGE = Path("C:/Users/canace/AppData/LocalLow/AstralCheckin-20261128/frontend-ui")
LOGS = ROOT / "logs/site-editor"
LOGS.mkdir(exist_ok=True)
NODE = "F:/qtMusic/local/node24/dist/node.exe"
MAVEN = "C:/apache-maven-3.9.6/bin/mvn.cmd"
environment = {name: value for name, value in os.environ.items()
               if name.upper() in {"SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP", "USERPROFILE", "APPDATA", "LOCALAPPDATA"}}
environment.update({
    "JAVA_HOME": "C:/Users/canace/.jdks/temurin-25.0.4.1",
    "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD": "1",
    "NODE_ENV": "test",
    "FRONT_TEST_JSDOM_PATH": "F:/qtMusic/qt-pc/node_modules/.pnpm/jsdom@26.1.0/node_modules/jsdom",
    "NEXT_TELEMETRY_DISABLED": "1",
    "BACKEND_URL": "http://127.0.0.1:27000",
    "NEXT_PUBLIC_API_URL": "",
})
phase = sys.argv[2] if len(sys.argv) > 2 else "green"


def run(label, command, cwd=REPO):
    target = f"{phase}-{label}"
    (LOGS / f"{target}.command.json").write_text(json.dumps(command), encoding="utf-8")
    with (LOGS / f"{target}.log").open("w", encoding="utf-8") as output:
        result = subprocess.run(command, cwd=cwd, env=environment, stdout=output,
                                stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
    (LOGS / f"{target}.exit").write_text(str(result.returncode), encoding="utf-8")
    print(f"{target}: {result.returncode}", flush=True)
    report_dir = LOGS / f"{target}-reports"
    if label in {"focused-back", "package"}:
        report_dir.mkdir(exist_ok=True)
        for report in (REPO / "astral-plugin/target/surefire-reports").glob("TEST-*Checkin*.xml"):
            if report.stat().st_mtime >= started:
                import xml.etree.ElementTree as ET
                tree = ET.parse(report)
                for properties in list(tree.getroot().findall("properties")):
                    tree.getroot().remove(properties)
                tree.write(report_dir / report.name, encoding="utf-8", xml_declaration=True)
    if result.returncode:
        sys.exit(result.returncode)


import time
started = time.time()
mode = sys.argv[1]
if mode in {"package", "focused-back"}:
    inputs = [REPO / "pom.xml"]
    for module in REPO.glob("astral-*"):
        if (module / "pom.xml").exists():
            inputs.append(module / "pom.xml")
            inputs.extend(item for item in (module / "src").rglob("*") if item.is_file())
    manifest = [{"path": item.relative_to(REPO).as_posix(), "sha256": hashlib.sha256(item.read_bytes()).hexdigest()}
                for item in sorted(inputs)]
    tests = "CheckinWritePersistenceTest,CheckinReadBoundaryTest,CheckinHttpTransportTest,CheckinDeviceFlowPersistenceTest" if mode == "package" else "CheckinWritePersistenceTest"
    run(mode, [MAVEN, "-B", "-ntp", "-pl", "astral-server" if mode == "package" else "astral-plugin",
               "-am", f"-Dtest={tests}", "-Dsurefire.failIfNoSpecifiedTests=false",
               "-Daudit.postgres.port=29685", "package" if mode == "package" else "test"])
    for entry in manifest:
        assert hashlib.sha256((REPO / entry["path"]).read_bytes()).hexdigest() == entry["sha256"], entry["path"]
    (LOGS / f"{phase}-{mode}-inputs.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    if mode == "package":
        jar = REPO / "astral-server/target/astral-server-1.0.0.jar"
        digest = hashlib.sha256(jar.read_bytes()).hexdigest()
        destination = ROOT / "artifacts" / f"astral-server-{digest[:16]}.jar"
        shutil.copy2(jar, destination)
        (ROOT / "backend-ui-inputs.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
        (ROOT / "backend-ui-artifact.json").write_text(json.dumps(
            {"jar": str(destination), "sha256": digest, "inputs": len(manifest)}, indent=2), encoding="utf-8")
elif mode == "frontend":
    for label, arguments in [
        ("lint", ["node_modules/eslint/bin/eslint.js", "src"]),
        ("format", ["node_modules/prettier/bin/prettier.cjs", "--check", "src"]),
        ("types", ["node_modules/typescript/bin/tsc", "--noEmit"]),
        ("frontend-tests", ["--test", "--test-reporter=tap", "--test-concurrency=1",
                            *[str(item.relative_to(STAGE)) for item in sorted((STAGE / "tests").glob("*.test.cjs"))]]),
    ]:
        run(label, [NODE, *arguments], STAGE)
elif mode == "focused-front":
    run(mode, [NODE, "--test", "--test-concurrency=1", "tests/checkin-site-editor.test.cjs"], STAGE)
elif mode == "build":
    environment["NODE_ENV"] = "production"
    run(mode, [NODE, "node_modules/next/dist/bin/next", "build"], STAGE)
elif mode in {"format-java", "check-java"}:
    run(mode, [MAVEN, "-B", "-ntp", "-pl", "astral-plugin",
               "-DspotlessFiles=.*CheckinService[.]java,.*CheckinWritePersistenceTest[.]java",
               "spotless:apply" if mode == "format-java" else "spotless:check"])
else:
    raise ValueError(mode)
