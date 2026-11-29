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
LOGS = ROOT / "logs/proxy-controls"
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


def run(label, command, cwd=REPO):
    (LOGS / f"{label}.command.json").write_text(json.dumps(command), encoding="utf-8")
    with (LOGS / f"{label}.log").open("w", encoding="utf-8") as output:
        result = subprocess.run(command, cwd=cwd, env=environment, stdout=output,
                                stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
    (LOGS / f"{label}.exit").write_text(str(result.returncode), encoding="utf-8")
    print(f"{label}: {result.returncode}", flush=True)
    if result.returncode:
        sys.exit(result.returncode)


mode = sys.argv[1]
if mode in {"package", "focused-back"}:
    inputs = [REPO / "pom.xml"]
    for module in REPO.glob("astral-*"):
        if (module / "pom.xml").exists():
            inputs.append(module / "pom.xml")
            inputs.extend(item for item in (module / "src").rglob("*") if item.is_file())
    manifest = [{"path": item.relative_to(REPO).as_posix(), "sha256": hashlib.sha256(item.read_bytes()).hexdigest()}
                for item in sorted(inputs)]
    tests = ",".join([
        "CheckinProxyPostgresTest", "CheckinReadBoundaryTest", "VlessProfileTest", "ProxySubscriptionParserTest",
        "CheckinDeviceFlowPersistenceTest", "CheckinDeviceExecutionPostgresTest", "CheckinWritePersistenceTest",
        "JobCheckinSeedMigrationTest", "JobSchemaPersistenceTest",
    ])
    if mode == "focused-back":
        run(mode, [MAVEN, "-B", "-ntp", "-pl", "astral-plugin", "-am",
                   "-Dtest=CheckinProxyPostgresTest", "-Dsurefire.failIfNoSpecifiedTests=false",
                   "-Daudit.postgres.port=29685", "test"])
        sys.exit(0)
    run(mode, [MAVEN, "-B", "-ntp", "-pl", "astral-server", "-am", f"-Dtest={tests}",
               "-Dsurefire.failIfNoSpecifiedTests=false", "-Daudit.postgres.port=29685", "package"])
    for entry in manifest:
        assert hashlib.sha256((REPO / entry["path"]).read_bytes()).hexdigest() == entry["sha256"], entry["path"]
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
    run(mode, [NODE, "--test", "--test-concurrency=1", "tests/checkin-proxy-editor.test.cjs"], STAGE)
elif mode == "build":
    environment["NODE_ENV"] = "production"
    run(mode, [NODE, "node_modules/next/dist/bin/next", "build"], STAGE)
elif mode == "format-front":
    files = [
        "src/components/checkin/CheckinManagement.tsx",
        "src/components/checkin/CheckinWorkflowEditors.tsx",
        "src/api/checkin.ts",
    ]
    run(mode, [NODE, "node_modules/prettier/bin/prettier.cjs", "--write", *files], STAGE)
    for relative in files:
        shutil.copy2(STAGE / relative, REPO / "astral-front" / relative)
elif mode in {"format-java", "check-java"}:
    patterns = ".*CheckinProxy.*[.]java,.*CheckinReadService[.]java,.*CheckinExecutionPersistence[.]java,.*CheckinDeviceFlowPersistenceTest[.]java,.*CheckinDeviceExecutionPostgresTest[.]java,.*CheckinWritePersistenceTest[.]java,.*JobCheckinSeedMigrationTest[.]java"
    run(mode, [MAVEN, "-B", "-ntp", "-pl", "astral-plugin,astral-server", "-DspotlessFiles=" + patterns,
               "spotless:apply" if mode == "format-java" else "spotless:check"])
else:
    raise ValueError(mode)
