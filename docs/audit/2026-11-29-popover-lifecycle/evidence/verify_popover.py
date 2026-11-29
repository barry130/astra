import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys


ROOT = Path(__file__).resolve().parent
REPO = Path("F:/qtMusic/astral")
STAGE = Path("C:/Users/canace/AppData/LocalLow/AstralCheckin-20261128/frontend-ui")
NODE = "F:/qtMusic/local/node24/dist/node.exe"
LOGS = ROOT / "logs" / "popover"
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


if "--baseline" in sys.argv:
    target = STAGE / "src/components/ui/popover.tsx"
    current = target.read_bytes()
    original = subprocess.check_output(["git", "show", "HEAD:astral-front/src/components/ui/popover.tsx"], cwd=REPO)
    try:
        target.write_bytes(original)
        result = run("red-baseline", ["--test", "--test-reporter=tap", "tests/popover-lifecycle.test.cjs"])
        (LOGS / "red-baseline-input.json").write_text(json.dumps({
            "baseline": "HEAD:astral-front/src/components/ui/popover.tsx",
            "sha256": hashlib.sha256(original).hexdigest(),
            "exit": result,
            "other_inputs": "frontend-ui-inputs.json",
        }, indent=2), encoding="utf-8")
        if result == 0:
            raise RuntimeError("Expected original Popover lifecycle to fail regression")
    finally:
        target.write_bytes(current)
else:
    commands = [
        ("lint", ["node_modules/eslint/bin/eslint.js", "src"]),
        ("format", ["node_modules/prettier/bin/prettier.cjs", "--check", "src"]),
        ("ui-format", ["node_modules/prettier/bin/prettier.cjs", "--ignore-path", ".gitignore", "--check", "src/components/ui/dialog.tsx", "src/components/ui/popover.tsx"]),
        ("types", ["node_modules/typescript/bin/tsc", "--noEmit"]),
        ("tests", ["--test", "--test-reporter=tap", "--test-concurrency=1", *[str(item.relative_to(STAGE)) for item in sorted((STAGE / "tests").glob("*.test.cjs"))]]),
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
