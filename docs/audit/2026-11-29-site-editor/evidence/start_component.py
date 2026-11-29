import hashlib
import json
import shutil
import sys
import time
import urllib.request

import start_preview as preview


component = sys.argv[1]
if component not in {"backend", "frontend"}:
    raise ValueError("Expected backend or frontend")
port = 27000 if component == "backend" else 3000
if preview.listening(port):
    raise RuntimeError(f"Port {port} occupied; verify and stop its owned process first")
preview.PROCESSES.update(json.loads((preview.ROOT / "processes.json").read_text(encoding="utf-8")))
if component == "backend":
    if hashlib.sha256(preview.JAR.read_bytes()).hexdigest() != preview.EXPECTED_JAR:
        raise RuntimeError("Artifact hash mismatch")
    inputs = json.loads((preview.ROOT / "backend-ui-inputs.json").read_text(encoding="utf-8"))
    for entry in inputs:
        if hashlib.sha256((preview.REPO / entry["path"]).read_bytes()).hexdigest() != entry["sha256"]:
            raise RuntimeError(f"Backend input changed: {entry['path']}")
    config = preview.ROOT / "application-preview.properties"
    process = preview.spawn(
        "backend",
        [preview.JAVA, "-Dastral.schema.sync-on-startup=false", "-jar", preview.JAR,
         "--spring.profiles.active=preview",
         "--spring.config.location=classpath:/application.yml," + config.as_uri()],
        preview.ROOT,
        {**preview.ENVIRONMENT,
         "ASTRAL_CHECKIN_XRAY_EXECUTABLE": "F:/qtMusic/local/xray-v26.11.9/xray.exe"},
    )
else:
    inputs = json.loads((preview.ROOT / "frontend-ui-inputs.json").read_text(encoding="utf-8"))
    for entry in inputs:
        for base, key in ((preview.REPO / "astral-front", "source"), (preview.FRONTEND, "staged")):
            if hashlib.sha256((base / entry["path"]).read_bytes()).hexdigest() != entry[key]:
                raise RuntimeError(f"Frontend input changed: {entry['path']}")
    shutil.copytree(preview.FRONTEND / ".next/static", preview.STANDALONE / ".next/static", dirs_exist_ok=True)
    shutil.copytree(preview.FRONTEND / "public", preview.STANDALONE / "public", dirs_exist_ok=True)
    process = preview.spawn(
        "frontend", [preview.NODE, preview.STANDALONE / "server.js"], preview.STANDALONE,
        {**preview.ENVIRONMENT, "NODE_ENV": "production", "HOSTNAME": "127.0.0.1",
         "PORT": "3000", "BACKEND_URL": "http://127.0.0.1:27000"},
    )
preview.wait_for(process, port)
if component == "backend":
    deadline = time.monotonic() + 90
    while True:
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/actuator/health/readiness", timeout=5) as response:
                if json.load(response)["status"] == "UP":
                    break
        except (OSError, ValueError):
            pass
        if process.poll() is not None or time.monotonic() > deadline:
            raise RuntimeError("Backend readiness failed")
        time.sleep(1)
print(json.dumps({"component": component, "pid": process.pid, "port": port, "ready": True}))
