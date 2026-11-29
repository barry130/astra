import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parent
REPO = Path("F:/qtMusic/astral")
LOGS = ROOT / "logs/vless-compat"
LOGS.mkdir(exist_ok=True)
MAVEN = "C:/apache-maven-3.9.6/bin/mvn.cmd"
environment = {
    name: value for name, value in os.environ.items()
    if name.upper() in {"SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP", "USERPROFILE", "APPDATA", "LOCALAPPDATA"}
}
environment.update({
    "JAVA_HOME": "C:/Users/canace/.jdks/temurin-25.0.4.1",
    "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD": "1",
})


def run(label, command):
    (LOGS / f"{label}.command.json").write_text(json.dumps(command), encoding="utf-8")
    with (LOGS / f"{label}.log").open("w", encoding="utf-8") as output:
        result = subprocess.run(command, cwd=REPO, env=environment, stdout=output,
                                stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
    (LOGS / f"{label}.exit").write_text(str(result.returncode), encoding="utf-8")
    print(f"{label}: {result.returncode}", flush=True)
    if result.returncode:
        sys.exit(result.returncode)


mode = sys.argv[1]
tests = "VlessProfileTest,ProxySubscriptionParserTest,ProxyProtocolsTest,XrayTunnelTest,CheckinProxyPostgresTest,Hysteria2ProfileTest,Hysteria2TunnelTest"
if mode in {"red", "focused", "package"}:
    inputs = [REPO / "pom.xml"]
    for module in REPO.glob("astral-*"):
        if (module / "pom.xml").exists():
            inputs.append(module / "pom.xml")
            inputs.extend(item for item in (module / "src").rglob("*") if item.is_file())
    manifest = [{"path": item.relative_to(REPO).as_posix(), "sha256": hashlib.sha256(item.read_bytes()).hexdigest()}
                for item in sorted(inputs)]
    selected = "VlessProfileTest" if mode == "red" else tests
    run(mode, [MAVEN, "-B", "-ntp", "-pl", "astral-server", "-am",
               f"-Dtest={selected}", "-Dsurefire.failIfNoSpecifiedTests=false",
               "-Daudit.postgres.port=29685",
               "-Dastral.checkin.proxy.xray-executable=F:/qtMusic/local/xray-v26.11.9/xray.exe",
               "package" if mode == "package" else "test"])
    if mode == "package":
        for entry in manifest:
            if hashlib.sha256((REPO / entry["path"]).read_bytes()).hexdigest() != entry["sha256"]:
                raise RuntimeError("Build input changed: " + entry["path"])
        artifact = REPO / "astral-server/target/astral-server-1.0.0.jar"
        digest = hashlib.sha256(artifact.read_bytes()).hexdigest()
        destination = ROOT / "artifacts" / f"astral-server-{digest[:16]}.jar"
        shutil.copy2(artifact, destination)
        (ROOT / "backend-ui-inputs.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
        (ROOT / "backend-ui-artifact.json").write_text(json.dumps(
            {"jar": str(destination), "sha256": digest, "inputs": len(manifest)}, indent=2), encoding="utf-8")
elif mode in {"format", "check"}:
    run(mode, [MAVEN, "-B", "-ntp", "-pl", "astral-plugin",
               "-DspotlessFiles=.*VlessProfile.*[.]java,.*ProxySubscriptionParser[.]java,.*XrayTunnelTest[.]java,.*CheckinProxyPostgresTest[.]java",
               "spotless:apply" if mode == "format" else "spotless:check"])
else:
    raise ValueError(mode)
