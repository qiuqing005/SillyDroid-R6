"""Stage an upstream or locally built ARM64 runtime for the Android app."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import zipfile


ROOT = Path(__file__).resolve().parents[1]
TARGET = ROOT / "android-tavern/app/src/main"
UPSTREAM_SHA256 = "6bb4e1a1f55b96ddcda984e8a5db43588c4c7ea1717865448baa3ed0325773ef"
ROOTFS = "assets/bootstrap/rootfs"
LIBS = "jniLibs/arm64-v8a"


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def stage(archive, expected_hash):
    if sha256(archive) != expected_hash.lower():
        raise ValueError("Unexpected runtime SHA-256")
    with zipfile.ZipFile(archive) as source:
        names = set(source.namelist())
        if len(names) != len(source.infolist()):
            raise ValueError("Duplicate runtime entries")
        manifest = json.loads(source.read(f"{ROOTFS}/rootfs-manifest.json"))
        if manifest["runtimeMode"] != "termux-host":
            raise ValueError("Unsupported runtime")
        libraries = {name for name in names if re.fullmatch(LIBS + r"/lib[\w.+-]+\.so", name)}
        for name in ("node", "git", "git-remote-http", "curl", "sh"):
            if f"{LIBS}/libtermux-{name}.so" not in libraries:
                raise ValueError(f"Missing native entry: {name}")
        lib_dir = TARGET / LIBS
        lib_dir.mkdir(parents=True, exist_ok=True)
        if any(f"{LIBS}/{file.name}" not in libraries for file in lib_dir.glob("*.so")):
            raise ValueError("Unrelated native libraries present. Use a clean checkout.")
        for part in ("fs", "usr"):
            file = Path(source.extract(f"{ROOTFS}/rootfs-{part}.zip", TARGET))
            if (file.stat().st_size != manifest["archiveSizeBytes"][part]
                    or sha256(file) != manifest["archiveSha256"][part]):
                raise ValueError(f"Invalid rootfs archive: {part}")
            with zipfile.ZipFile(file) as inner:
                # Android's streaming extractor counts directories as well as files.
                manifest["archiveEntryCounts"][part] = len(inner.infolist())
                if part == "usr":
                    inner.getinfo("lib/node_modules/npm/lib/cli.js")
                    inner.getinfo("lib/node_modules/npm/bin/npm-cli.js")
                    inner.getinfo("lib/node_modules/npm/bin/npx-cli.js")
        for name in sorted(libraries):
            source.extract(name, TARGET)
        (TARGET / ROOTFS / "rootfs-manifest.json").write_text(
            json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
        print("ARM64 runtime staged:", len(libraries), "libraries,", manifest["archiveEntryCounts"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--sha256", default=UPSTREAM_SHA256, help="Expected digest for a local build")
    args = parser.parse_args()
    stage(args.archive, args.sha256)
