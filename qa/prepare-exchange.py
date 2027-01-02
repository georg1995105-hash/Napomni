"""Materialize the pinned 1.0.6 peer only for the mixed-version Android test."""
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[1]
REVISION = "00ed19dc08857a751665a654c475790789eb044b"
PACKAGE = "pro.veor.d3reminder"
SOURCE = "app/src/main/java/pro/veor/d3reminder"
DEST = ROOT / "app/src/androidTest/java/pro/veor/d3reminder/generated"
BLOBS = {
    "CommonSync.kt": "6ba98446fa508d6b2f18afd5360977ea1171ea08",
    "CommonStore.kt": "483f2d9e4fe1ad214a39226883ae17f180b2c417",
}


def once(text, before, after):
    if text.count(before) != 1:
        raise ValueError(f"Unexpected 1.0.6 source around {before!r}")
    return text.replace(before, after)


def peer(name, blob):
    ref = f"{REVISION}:{SOURCE}/{name}"
    actual = subprocess.check_output(["git", "rev-parse", "--verify", ref], cwd=ROOT)
    if actual.decode().strip() != blob:
        raise ValueError(f"Unexpected 1.0.6 blob for {name}")
    text = subprocess.check_output(["git", "show", ref], cwd=ROOT).decode("utf-8")
    header = f"package {PACKAGE}.exchange106\n"
    if name == "CommonSync.kt":
        text = once(text, 'alias="common-dav-v1"', 'alias="test-exchange-106-dav"')
    else:
        text = once(text, 'space:String="common"', 'space:String="exchange106"')
        # This UI helper is referenced by addUri, outside the DAV path under test.
        header += f"\nimport {PACKAGE}.preview\n"
    return once(text, f"package {PACKAGE}\n", header).encode("utf-8")


files = {Path("exchange106") / name: peer(name, blob) for name, blob in BLOBS.items()}
files[Path("ExchangeTest.kt")] = (ROOT / "qa/ExchangeTest.kt").read_bytes()
for path, content in files.items():
    target = DEST / path
    target.parent.mkdir(parents=True, exist_ok=True)
    if target.exists():
        if target.read_bytes() != content:
            raise ValueError(f"Conflicting generated source: {path}")
    else:
        with target.open("xb") as output:
            output.write(content)
print(f"ExchangeTest prepared with 1.0.6 sources at {REVISION}")
