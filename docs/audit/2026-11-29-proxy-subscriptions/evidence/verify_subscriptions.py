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
LOGS = ROOT / "logs/subscriptions"
LOGS.mkdir(exist_ok=True)
NODE = "F:/qtMusic/local/node24/dist/node.exe"
MAVEN = "C:/apache-maven-3.9.6/bin/mvn.cmd"
environment = {
    name: value for name, value in os.environ.items()
    if name.upper() in {"SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP", "USERPROFILE", "APPDATA", "LOCALAPPDATA"}
}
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
    (LOGS / f"{label}.exit").write_text(str(result.returncode))
    print(f"{label}: {result.returncode}", flush=True)
    if result.returncode:
        sys.exit(result.returncode)


tests = "ProxySubscriptionParserTest,CheckinSubscriptionDownloaderTest,CheckinProxyPostgresTest,ProxyProtocolsTest,XrayTunnelTest,CheckinWritePersistenceTest,CheckinDeviceFlowPersistenceTest,CheckinDeviceExecutionPostgresTest,JobSchemaPersistenceTest,JobCheckinSeedMigrationTest"
mode = sys.argv[1]
if mode == "final-package":
    tests = "ProxySubscriptionParserTest,CheckinSubscriptionDownloaderTest,CheckinProxyPostgresTest,ProxyProtocolsTest,XrayTunnelTest,JobSchemaPersistenceTest,JobCheckinSeedMigrationTest"
if mode in {"backend", "package", "final-package"}:
    inputs = [REPO / "pom.xml"]
    for module in REPO.glob("astral-*"):
        if (module / "pom.xml").exists():
            inputs.append(module / "pom.xml")
            inputs.extend(item for item in (module / "src").rglob("*") if item.is_file())
    manifest = [{"path": item.relative_to(REPO).as_posix(), "sha256": hashlib.sha256(item.read_bytes()).hexdigest()}
                for item in sorted(inputs)]
    run(mode, [MAVEN, "-B", "-ntp", "-pl", "astral-server", "-am",
               f"-Dtest={tests}", "-Dsurefire.failIfNoSpecifiedTests=false", "-Daudit.postgres.port=29685",
               "-Dastral.checkin.proxy.xray-executable=F:/qtMusic/local/xray-v26.11.9/xray.exe",
               "test" if mode == "backend" else "package"])
    if mode != "backend":
        for item in manifest:
            if hashlib.sha256((REPO / item["path"]).read_bytes()).hexdigest() != item["sha256"]:
                raise RuntimeError("Build input changed: " + item["path"])
        artifact = REPO / "astral-server/target/astral-server-1.0.0.jar"
        digest = hashlib.sha256(artifact.read_bytes()).hexdigest()
        destination = ROOT / "artifacts" / f"astral-server-{digest[:16]}.jar"
        shutil.copy2(artifact, destination)
        (ROOT / "backend-ui-inputs.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
        (ROOT / "backend-ui-artifact.json").write_text(json.dumps({"jar": str(destination), "sha256": digest,
                                                                 "inputs": len(manifest)}, indent=2), encoding="utf-8")
elif mode == "frontend":
    for label, args in [
        ("lint", ["node_modules/eslint/bin/eslint.js", "src"]),
        ("format", ["node_modules/prettier/bin/prettier.cjs", "--check", "src"]),
        ("types", ["node_modules/typescript/bin/tsc", "--noEmit"]),
        ("frontend-tests", ["--test", "--test-reporter=tap", "--test-concurrency=1",
                            *[str(item.relative_to(STAGE)) for item in sorted((STAGE / "tests").glob("*.test.cjs"))]]),
    ]:
        run(label, [NODE, *args], STAGE)
elif mode == "build":
    environment["NODE_ENV"] = "production"
    run("build", [NODE, "node_modules/next/dist/bin/next", "build"], STAGE)
elif mode == "focused-ui":
    run("focused-ui", [NODE, "--test", "--test-concurrency=1", "tests/checkin-proxy-subscription.test.cjs"], STAGE)
else:
    raise ValueError(mode)
