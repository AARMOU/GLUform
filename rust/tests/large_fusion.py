"""Check a large ZIP with known geometry. Pass --cadhost for the native import test."""

import argparse
from hashlib import sha256
import json
from pathlib import Path
from shutil import copyfile
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZIP_STORED, ZipFile, ZipInfo

MIB = 1024 * 1024
CUBE_HASH = "f582967230959a5bb58f9364e4203052adecd7dee0cd37abdfe7de64dd1c62ff"


def make_fixture(source, target):
    if sha256(source.read_bytes()).hexdigest() != CUBE_HASH:
        raise ValueError("Use the generated_unit_cube.f3d fixture pinned in the Fusion workflow")
    copyfile(source, target)
    with ZipFile(target, "a") as archive:
        padding = ZipInfo("GLUform-test/size-only.bin")
        padding.compress_type = ZIP_STORED
        block = bytes(MIB)
        with archive.open(padding, "w") as out:
            for _ in range(112):
                out.write(block)
    assert 112 * MIB < target.stat().st_size < 113 * MIB
    with ZipFile(source) as cube, ZipFile(target) as check:
        assert check.testzip() is None
        assert len(check.namelist()) == len(cube.namelist()) + 1
        for name in cube.namelist():
            assert check.read(name) == cube.read(name)
    print(f"ZIP integrity and original cube entries verified for {target.stat().st_size:,} bytes")


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cube", type=Path)
    parser.add_argument("--cadhost", type=Path, help="Path to a previously built GLUform host")
    args = parser.parse_args()
    with TemporaryDirectory() as directory:
        part = Path(directory) / "large.f3d"
        make_fixture(args.cube, part)
        if args.cadhost is None:
            print("Container test only. Native import was not run.")
            return
        result = subprocess.run(
            [str(args.cadhost.resolve()), "exec", "doc.open", json.dumps({"path": str(part)})],
            check=True, capture_output=True, text=True, timeout=240,
        )
        reply = json.loads(result.stdout)
        assert reply["ok"] and reply["result"]["fusion_import"], reply
        assert list(part.parent.iterdir()) == [part]
        print("Native open succeeded and cleaned up temporary STEP data.")


if __name__ == "__main__":
    run()
