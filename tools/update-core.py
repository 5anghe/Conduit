"""Update Conduit's Concord pin and Flutter version from the official main branch."""

import gzip
import hashlib
import io
import json
import os
import re
import shutil
import sys
import tarfile
import tempfile
import tomllib
import zlib
from contextlib import closing
from datetime import date
from http.client import HTTPException, HTTPSConnection
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = "concord-net/concord"
CA_ACTION = ".github/actions/ca-bundle/action.yml"
CA_SCRIPT = "tool/fetch_ca_bundle.sh"
TOOLCHAIN = "rust-toolchain.toml"
NUMBER = r"(?:0|[1-9][0-9]*)"
PIN_FIELDS = {
    "revision": r"[0-9a-f]{40}",
    "sourceSha256": r"[0-9a-fA-F]{64}",
    "caBundle": r"cacert-[0-9]{4}-[0-9]{2}-[0-9]{2}\.pem",
    "caSha256": r"[0-9a-fA-F]{64}",
    "rustToolchain": rf"{NUMBER}\.{NUMBER}\.{NUMBER}",
}
VERSION = re.compile(
    rf"version: (?P<version>(?P<prefix>{NUMBER}\.{NUMBER})\."
    rf"(?P<patch>{NUMBER})\+(?P<code>[1-9][0-9]*))[ \t]*"
)
MAX_VERSION_CODE = 2**31 - 1  # Gradle reads the build number as a Kotlin Int.
METADATA = {
    "README.md", "AGENTS.md", "CHANGELOG.md", "CONTRIBUTING.md", "SECURITY.md",
    "LICENSE", "THIRD_PARTY_NOTICES.md", ".gitignore", ".github/CODEOWNERS",
    ".github/dependabot.yml", ".github/labels.json", ".github/PULL_REQUEST_TEMPLATE.md",
}


def fetch(host, path):
    headers = {"User-Agent": "Conduit-core-updater"}
    if host == "api.github.com":
        headers.update({"Accept": "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28"})
        if token := os.getenv("GH_TOKEN"):
            headers["Authorization"] = f"Bearer {token}"
    # http.client sends one request to this host and never follows redirects.
    with closing(HTTPSConnection(host, timeout=60)) as connection:
        connection.request("GET", path, headers=headers)
        with connection.getresponse() as response:
            if response.status != 200:
                raise ValueError(f"GET https://{host}{path} returned HTTP {response.status}")
            return response.read()


def api(path):
    result = json.loads(fetch("api.github.com", f"/repos/{REPOSITORY}/{path}"), object_pairs_hook=unique_fields)
    if not isinstance(result, dict):
        raise ValueError(f"Expected a GitHub API object for {path}")
    return result


def unique_fields(pairs):
    fields = dict(pairs)
    if len(fields) != len(pairs):
        raise ValueError("Duplicate JSON object key")
    return fields


def checked(field, value):
    if not isinstance(value, str) or not re.fullmatch(PIN_FIELDS[field], value):
        raise ValueError(f"Invalid {field}")
    if field == "caBundle":
        date.fromisoformat(value.removeprefix("cacert-").removesuffix(".pem"))
    return value


def validate_pin(pin):
    if not isinstance(pin, dict) or pin.keys() != PIN_FIELDS.keys():
        raise ValueError("Unexpected fields in core.lock.json")
    for field, value in pin.items():
        checked(field, value)


def app_version(pubspec):
    lines = list(re.finditer(r"^(?:version|'version'|\"version\")[ \t]*:[^\r\n]*", pubspec, re.M))
    if len(lines) == 1:
        version = VERSION.fullmatch(pubspec, *lines[0].span())
        if version and int(version["code"]) <= MAX_VERSION_CODE:
            return version
    raise ValueError("Expected one version: major.minor.patch+versionCode in flutter/pubspec.yaml")


def irrelevant(path):
    if not isinstance(path, str) or not path:
        raise ValueError("Invalid filename in GitHub comparison")
    return (
        path in METADATA
        or (path.startswith(("docs/", ".agents/")) and path.endswith(".md"))
        or (path.startswith(".github/ISSUE_TEMPLATE/") and path.endswith((".md", ".yml", ".yaml")))
    )


def changes_core(base, head):
    # The first page includes files for the whole comparison, even with one commit per page.
    comparison = api(f"compare/{base}...{head}?per_page=1")
    status = comparison["status"]
    merge_base = checked("revision", comparison["merge_base_commit"]["sha"])
    ahead, behind = comparison["ahead_by"], comparison["behind_by"]
    if (comparison["base_commit"]["sha"] != base or type(ahead) is not int or ahead < 0
            or type(behind) is not int or behind < 0):
        raise ValueError("Inconsistent GitHub comparison ancestry")
    if status == "behind" and ahead == 0 and behind > 0 and merge_base == head:
        raise ValueError(f"Upstream {head} is behind the pinned revision {base}")
    if status == "diverged" and ahead > 0 and behind > 0 and merge_base not in (base, head):
        # GitHub lists changes from the merge base, which hides files dropped from the pinned history.
        print(f"Upstream history diverged from {base}. Building {head} for verification.")
        return True
    if status != "ahead" or ahead == 0 or behind != 0 or merge_base != base:
        raise ValueError("Inconsistent GitHub comparison ancestry")

    files = comparison.get("files", [])
    if not isinstance(files, list):
        raise ValueError("Invalid files list in GitHub comparison")
    # GitHub reports at most 300 files. An absent or empty list cannot prove a docs-only change either.
    changed = not files or len(files) >= 300
    for entry in files:
        status = entry["status"]
        if status not in {"added", "removed", "modified", "renamed", "copied", "changed", "unchanged"}:
            raise ValueError("Unknown file status in GitHub comparison")
        if not irrelevant(entry["filename"]):
            changed = True
        if "previous_filename" in entry:
            if not irrelevant(entry["previous_filename"]):
                changed = True
        elif status in {"renamed", "copied"}:
            changed = True
    return changed


def script_ca_pins(script):
    """Read the helper's leading literal assignments without executing upstream shell code."""
    pins = {}
    for line in script.splitlines():
        line = line.partition(" #")[0].rstrip()
        if not line or line.startswith("#") or line == "set -euo pipefail":
            continue
        if len(pins) == 2:
            # Ignore the download logic, but reject later reassignments of either pin.
            if re.match(r"\s*(?:export\s+)?(?:name|sha256)\+?=", line):
                raise ValueError(f"Duplicate CA assignment in {CA_SCRIPT}")
            continue
        entry = re.fullmatch(r'''(name|sha256)=(['"]?)([A-Za-z0-9.-]+)\2''', line)
        if not entry or entry[1] in pins:
            raise ValueError(f"Invalid or duplicate CA assignment in {CA_SCRIPT}")
        pins[entry[1]] = entry[3]
    if len(pins) != 2:
        raise ValueError(f"Missing CA pins in {CA_SCRIPT}")
    return pins["name"], pins["sha256"]


def ca_pins(action, script=None):
    """Accept exactly one source: the composite action's env or its CA helper invocation."""
    def blocks(text, header, indent):
        return re.findall(rf"^{header}\n((?:{' ' * indent}[^\n]*\n)*)", text, re.M)

    lines = (line.partition(" #")[0].rstrip() for line in action.splitlines())
    text = "".join(line + "\n" for line in lines if line and not line.startswith("#"))
    sections = blocks(text, "runs:\n  using: composite\n  steps:", 4)
    if len(sections) != 1:
        raise ValueError(f"Unexpected composite step layout in {CA_ACTION}")
    envs = []
    calls = 0
    for step in blocks(sections[0], r"    - name: [^\n]+", 6):
        envs.extend(env for env in blocks(step, "      env:", 8) if "CA_BUNDLE" in env)
        calls += len(re.findall(rf"^      run: bash {re.escape(CA_SCRIPT)}(?:[ \t]|$)", step, re.M))
    if len(envs) + calls != 1:
        raise ValueError(f"Expected one CA pin source in {CA_ACTION}")
    if calls:
        if script is None:
            raise ValueError(f"Missing archive member: {CA_SCRIPT}")
        return script_ca_pins(script)

    pins = {}
    for line in envs[0].splitlines():
        entry = re.fullmatch(r'''        ([A-Za-z_][A-Za-z_0-9]*): +(['"]?)(.+?)\2''', line)
        if not entry or entry[1] in pins:
            raise ValueError(f"Invalid or duplicate CA env entry in {CA_ACTION}")
        pins[entry[1]] = entry[3]
    if not {"CA_BUNDLE", "CA_BUNDLE_SHA256"} <= pins.keys():
        raise ValueError(f"Missing CA pins in {CA_ACTION}")
    return pins["CA_BUNDLE"], pins["CA_BUNDLE_SHA256"]


def candidate_pin(revision):
    source = fetch("codeload.github.com", f"/{REPOSITORY}/tar.gz/{revision}")
    prefix = f"concord-{revision}/"
    required = {prefix + CA_ACTION, prefix + TOOLCHAIN}
    wanted = required | {prefix + CA_SCRIPT}
    contents = {}
    with (
        gzip.GzipFile(fileobj=io.BytesIO(source)) as unpacked,
        tarfile.open(fileobj=unpacked, mode="r|") as archive,
    ):
        for member in archive:
            if member.name in wanted:
                if not member.isfile() or member.name in contents:
                    raise ValueError(f"Expected one regular archive member at {member.name}")
                with archive.extractfile(member) as stream:
                    contents[member.name] = stream.read().decode("utf-8")
        # A tar end marker can arrive before gzip has checked its CRC and length trailer.
        unpacked.read()
    if missing := required - contents.keys():
        raise ValueError(f"Missing archive member: {', '.join(sorted(missing))}")
    bundle, ca_hash = ca_pins(contents[prefix + CA_ACTION], contents.get(prefix + CA_SCRIPT))
    toolchain = tomllib.loads(contents[prefix + TOOLCHAIN])
    pin = {
        "revision": revision,
        "sourceSha256": hashlib.sha256(source).hexdigest(),
        "caBundle": bundle,
        "caSha256": ca_hash.lower(),
        "rustToolchain": toolchain["toolchain"]["channel"],
    }
    validate_pin(pin)
    return pin


def publish(lock_path, lock_bytes, pubspec_path, pubspec_bytes):
    with tempfile.TemporaryDirectory(dir=lock_path.parent) as directory:
        stage = Path(directory)
        for path, data in ((lock_path, lock_bytes), (pubspec_path, pubspec_bytes)):
            staged = stage / path.name
            staged.write_bytes(data)
            shutil.copymode(path, staged)
        backup = stage / "original.lock"
        shutil.copy2(lock_path, backup)
        os.replace(stage / lock_path.name, lock_path)
        try:
            os.replace(stage / pubspec_path.name, pubspec_path)
        except BaseException:
            os.replace(backup, lock_path)
            raise


def update(root):
    lock_path = root / "core.lock.json"
    pin = json.loads(lock_path.read_text(encoding="utf-8"), object_pairs_hook=unique_fields)
    validate_pin(pin)
    current = pin["revision"]
    pubspec_path = root / "flutter/pubspec.yaml"
    pubspec = pubspec_path.read_bytes().decode("utf-8")
    version = app_version(pubspec)
    print(f"Current: {current} (app {version['version']})")

    ref = api("git/ref/heads/main")
    if ref["ref"] != "refs/heads/main" or ref["object"]["type"] != "commit":
        raise ValueError("Expected the official main branch to reference a commit")
    head = checked("revision", ref["object"]["sha"])
    print(f"Upstream main: {head}")
    if head == current:
        print(f"Already current (app {version['version']})")
        return
    if not changes_core(current, head):
        print(f"Only documentation or metadata changed. Keeping {current} (app {version['version']})")
        return

    code = int(version["code"]) + 1
    if code > MAX_VERSION_CODE:
        raise ValueError("The next Android versionCode exceeds the Gradle Int range")
    next_version = f"{version['prefix']}.{int(version['patch']) + 1}+{code}"
    print(f"Candidate: {head} (app {next_version})")
    next_pin = candidate_pin(head)
    start, end = version.span("version")
    next_pubspec = pubspec[:start] + next_version + pubspec[end:]
    lock_bytes = (json.dumps(next_pin, indent=2) + "\n").encode("utf-8")
    publish(lock_path, lock_bytes, pubspec_path, next_pubspec.encode("utf-8"))
    print("Updated core.lock.json and flutter/pubspec.yaml")


def main(root=ROOT):
    try:
        update(root)
    except (OSError, HTTPException, ValueError, KeyError, TypeError, tarfile.TarError, zlib.error, EOFError) as error:
        print(f"Core update failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
