import hashlib
import json
from pathlib import Path
import shutil


SOURCE = Path("F:/qtMusic/astral/astral-front")
TARGET = Path("C:/Users/canace/AppData/LocalLow/AstralCheckin-20261128/frontend-ui")
RECEIPT = Path(__file__).parent / "frontend-ui-inputs.json"
files = []
for directory in ("src", "tests", "public"):
    files.extend(item for item in (SOURCE / directory).rglob("*") if item.is_file())
files.extend(
    item
    for item in SOURCE.iterdir()
    if item.is_file()
    and (item.suffix in {".json", ".js", ".ts", ".mjs", ".cjs"} or item.name in {".prettierrc", ".prettierignore"})
    and item.name != "tsconfig.tsbuildinfo"
)
manifest = []
for source in files:
    relative = source.relative_to(SOURCE)
    destination = TARGET / relative
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, destination)
    manifest.append(
        {
            "path": str(relative),
            "source": hashlib.sha256(source.read_bytes()).hexdigest(),
            "staged": hashlib.sha256(destination.read_bytes()).hexdigest(),
        }
    )
RECEIPT.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
print(f"Staged {len(manifest)} files in {TARGET}")
