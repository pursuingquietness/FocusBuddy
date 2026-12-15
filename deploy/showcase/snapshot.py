"""Export the current deployment inputs without staging files or copying local config."""

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[2]
ROOT_FILES = {".dockerignore", "server/.mvn/settings.xml", "server/Dockerfile", "server/pom.xml"}
EXTRA_FILES = {
    "LICENSE",
    "compose.showcase.yml",
    "deploy/showcase/.env.example",
    "deploy/showcase/README.md",
    "deploy/showcase/init-db.sh",
    "deploy/showcase/redis-entrypoint.sh",
    "deploy/showcase/nginx.conf.template",
    "deploy/showcase/snapshot.py",
    "scripts/CheckReleaseJar.java",
    "scripts/focusbuddy-demo.mjs",
}
SPRING_CONFIG = {"application.yml", "application-prod.yml", "application-focusbuddy-dev.yml"}
PRIVATE_EXTENSIONS = {".jar", ".key", ".pem", ".p12", ".pfx", ".jks", ".ppk", ".keystore", ".log", ".dump"}


def git(*args):
    return subprocess.check_output(["git", "--no-optional-locks", *args], cwd=ROOT).decode("utf-8")


def deployment_inputs():
    tracked = set(git("ls-files", "-z").rstrip("\0").split("\0"))
    names = {name for name in tracked if name in ROOT_FILES or name.startswith(
        ("server/src/main/", "client/")
    )}
    for name in sorted(names | EXTRA_FILES):
        path = ROOT / name
        if not path.exists() and name not in EXTRA_FILES:
            continue  # A tracked deletion is part of this snapshot.
        if not path.is_file() or path.is_symlink() or not path.resolve().is_relative_to(ROOT):
            raise SystemExit(f"Invalid deployment input: {name}")
        relative = PurePosixPath(name)
        basename = relative.name.lower()
        if (relative.suffix.lower() in PRIVATE_EXTENSIONS or basename.endswith(".jar.original")
                or (basename.startswith(".env") and basename != ".env.example")
                or {"target", "dist", "node_modules", "tmp", ".local", ".git"} & set(relative.parts)
                or (re.fullmatch(r"(?:application|bootstrap).*\.(?:yml|yaml|properties)", basename)
                    and (basename not in SPRING_CONFIG or name != f"server/src/main/resources/{basename}"))):
            raise SystemExit(f"Private or generated input refused: {name}")
        yield name, path.read_bytes()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="directory for the source ZIP and checksum")
    args = parser.parse_args()
    files = dict(deployment_inputs())
    digests = {name: hashlib.sha256(content).hexdigest() for name, content in files.items()}
    source_sha = hashlib.sha256(json.dumps(digests, sort_keys=True).encode()).hexdigest()
    revision = "0.5.0-" + source_sha[:12]
    manifest = {
        "revision": revision,
        "baseCommit": git("rev-parse", "HEAD").strip(),
        "sourceSha256": source_sha,
        "files": digests,
    }
    files["SHOWCASE-MANIFEST.json"] = (json.dumps(manifest, indent=2, ensure_ascii=False) + "\n").encode()
    args.output.mkdir(parents=True, exist_ok=True)
    archive = args.output / f"focusbuddy-showcase-{revision}.zip"
    checksum = archive.with_suffix(".zip.sha256")
    if archive.exists() or checksum.exists():
        raise SystemExit(f"Snapshot already exists: {archive}")
    with zipfile.ZipFile(archive, "x") as output:
        for name, content in files.items():
            output.writestr(zipfile.ZipInfo(name), content, compress_type=zipfile.ZIP_DEFLATED)
    with archive.open("rb") as source:
        digest = hashlib.file_digest(source, "sha256").hexdigest()
    checksum.write_text(f"{digest}  {archive.name}\n", encoding="ascii")
    print(f"{revision}: {len(digests)} inputs, {archive}")


if __name__ == "__main__":
    main()
