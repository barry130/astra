import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
REPO = Path("F:/qtMusic/astral")
LOGS = ROOT / "logs/vless-ech"
LOGS.mkdir(exist_ok=True)
MAVEN = "C:/apache-maven-3.9.6/bin/mvn.cmd"
environment = {name: value for name, value in os.environ.items()
               if name.upper() in {"SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP", "USERPROFILE", "APPDATA", "LOCALAPPDATA"}}
environment.update({
    "JAVA_HOME": "C:/Users/canace/.jdks/temurin-25.0.4.1",
    "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD": "1",
})
mode = sys.argv[1]
label = sys.argv[2] if len(sys.argv) > 2 else mode
started = time.time()
inputs = [REPO / "pom.xml"]
for module in REPO.glob("astral-*"):
    if (module / "pom.xml").exists():
        inputs.append(module / "pom.xml")
        inputs.extend(item for item in (module / "src").rglob("*") if item.is_file())
manifest = [{"path": item.relative_to(REPO).as_posix(), "sha256": hashlib.sha256(item.read_bytes()).hexdigest()}
            for item in sorted(inputs)]
(LOGS / f"{label}-inputs.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
tests = ("VlessProfileTest,ProxySubscriptionParserTest,ProxyProtocolsTest,XrayTunnelTest,"
         "CheckinProxyPostgresTest,Hysteria2ProfileTest,Hysteria2TunnelTest")
if mode in {"red", "focused", "package"}:
    selected = "VlessProfileTest" if mode == "red" else tests
    command = [MAVEN, "-B", "-ntp", "-pl", "astral-server" if mode == "package" else "astral-plugin",
               "-am", f"-Dtest={selected}", "-Dsurefire.failIfNoSpecifiedTests=false",
               "-Daudit.postgres.port=29685",
               "-Dastral.checkin.proxy.xray-executable=F:/qtMusic/local/xray-v26.11.9/xray.exe",
               "package" if mode == "package" else "test"]
elif mode in {"format", "check"}:
    command = [MAVEN, "-B", "-ntp", "-pl", "astral-plugin",
               "-DspotlessFiles=.*VlessProfile.*[.]java,.*XrayTunnelTest[.]java,.*CheckinProxyPostgresTest[.]java",
               "spotless:apply" if mode == "format" else "spotless:check"]
else:
    raise ValueError(mode)
(LOGS / f"{label}.command.json").write_text(json.dumps(command), encoding="utf-8")
with (LOGS / f"{label}.log").open("w", encoding="utf-8") as output:
    result = subprocess.run(command, cwd=REPO, env=environment, stdout=output,
                            stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
(LOGS / f"{label}.exit").write_text(str(result.returncode), encoding="utf-8")
if mode in {"red", "focused", "package"}:
    reports = LOGS / f"{label}-reports"
    reports.mkdir(exist_ok=True)
    for report in (REPO / "astral-plugin/target/surefire-reports").glob("TEST-*.xml"):
        if report.stat().st_mtime >= started:
            tree = ET.parse(report)
            for properties in list(tree.getroot().findall("properties")):
                tree.getroot().remove(properties)
            tree.write(reports / report.name, encoding="utf-8", xml_declaration=True)
    for entry in manifest:
        assert hashlib.sha256((REPO / entry["path"]).read_bytes()).hexdigest() == entry["sha256"], entry["path"]
print(f"{mode}: {result.returncode}", flush=True)
if result.returncode:
    sys.exit(result.returncode)
if mode == "package":
    jar = REPO / "astral-server/target/astral-server-1.0.0.jar"
    digest = hashlib.sha256(jar.read_bytes()).hexdigest()
    destination = ROOT / "artifacts" / f"astral-server-{digest[:16]}.jar"
    shutil.copy2(jar, destination)
    (ROOT / "backend-ui-inputs.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    receipt = {"jar": str(destination), "sha256": digest, "inputs": len(manifest)}
    for target in [ROOT / "backend-ui-artifact.json", LOGS / "artifact.json"]:
        target.write_text(json.dumps(receipt, indent=2), encoding="utf-8")
