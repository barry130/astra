import json
import os
from pathlib import Path
import subprocess
import sys


ROOT = Path(__file__).resolve().parent
STAGE = Path("C:/Users/canace/AppData/LocalLow/AstralCheckin-20261128/frontend-ui")
NODE = "F:/qtMusic/local/node24/dist/node.exe"
LOGS = ROOT / "logs" / "proxy"
LOGS.mkdir(exist_ok=True)
environment = {
    name: value for name, value in os.environ.items()
    if name.upper() in {"SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP", "USERPROFILE", "APPDATA", "LOCALAPPDATA"}
}
environment.update({
    "NODE_ENV": "test",
    "FRONT_TEST_JSDOM_PATH": "F:/qtMusic/qt-pc/node_modules/.pnpm/jsdom@26.1.0/node_modules/jsdom",
    "NEXT_TELEMETRY_DISABLED": "1",
    "BACKEND_URL": "http://127.0.0.1:27000",
    "NEXT_PUBLIC_API_URL": "",
})


def run(label, arguments):
    command = [NODE, *arguments]
    (LOGS / f"{label}.command.json").write_text(json.dumps(command), encoding="utf-8")
    with (LOGS / f"{label}.log").open("w", encoding="utf-8") as output:
        result = subprocess.run(command, cwd=STAGE, env=environment, stdout=output,
                                stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
    (LOGS / f"{label}.exit").write_text(str(result.returncode), encoding="utf-8")
    print(f"{label}: {result.returncode}", flush=True)
    return result.returncode


if "--baseline" in sys.argv or "--focused" in sys.argv:
    label = "red-baseline" if "--baseline" in sys.argv else "focused"
    sys.exit(run(label, ["--test", "--test-reporter=tap", "tests/checkin-proxy-editor.test.cjs"]))

commands = [
    ("lint", ["node_modules/eslint/bin/eslint.js", "src"]),
    ("format", ["node_modules/prettier/bin/prettier.cjs", "--check", "src"]),
    ("types", ["node_modules/typescript/bin/tsc", "--noEmit"]),
    ("tests", ["--test", "--test-reporter=tap", "--test-concurrency=1",
               *[str(item.relative_to(STAGE)) for item in sorted((STAGE / "tests").glob("*.test.cjs"))]]),
    ("build", ["node_modules/next/dist/bin/next", "build"]),
]
for label, arguments in commands:
    if "--build-only" in sys.argv and label != "build":
        continue
    if "--no-build" in sys.argv and label == "build":
        continue
    if label == "build":
        environment["NODE_ENV"] = "production"
    result = run(label, arguments)
    if result:
        sys.exit(result)
