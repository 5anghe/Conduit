import hashlib
import importlib.util
import io
import json
import os
import runpy
import tarfile
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import Mock, patch


SCRIPT = Path(__file__).resolve().parents[1] / "tools/update-core.py"
spec = importlib.util.spec_from_file_location("update_core", SCRIPT)
updater = importlib.util.module_from_spec(spec)
spec.loader.exec_module(updater)

BASE = "1" * 40
HEAD = "2" * 40
CA_HASH = "abc12345" * 8
CA_NAME = "cacert-2026-10-22.pem"
API = "https://api.github.com/repos/concord-net/concord"
REF = f"{API}/git/ref/heads/main"
COMPARE = f"{API}/compare/{BASE}...{HEAD}?per_page=1"
SOURCE = f"https://codeload.github.com/concord-net/concord/tar.gz/{HEAD}"
CA_PATH = ".github/actions/ca-bundle/action.yml"
CA_SCRIPT_PATH = "tool/fetch_ca_bundle.sh"
PIN = {
    "revision": BASE,
    "sourceSha256": "3" * 64,
    "caBundle": "cacert-2026-09-25.pem",
    "caSha256": "4" * 64,
    "rustToolchain": "1.100.0",
}
PUBSPEC = b"name: conduit\r\nversion: 0.3.1+6\r\n# Previous version: 0.3.1+6\r\n"
ACTION = f"""name: ca-bundle
runs:
  using: composite
  steps:
    - name: Install certificates
      shell: bash
      env:
        CA_BUNDLE: {CA_NAME}
        CA_BUNDLE_SHA256: {CA_HASH}
      run: |
        CA_BUNDLE: this is shell text
        CA_BUNDLE_SHA256: this is shell text too
"""
SCRIPT_ACTION = """name: ca-bundle
runs:
  using: composite
  steps:
    - name: Cache CA certificates
      with:
        key: ca-${{ hashFiles('tool/fetch_ca_bundle.sh') }}
    - name: Install CA certificates
      shell: bash
      run: bash tool/fetch_ca_bundle.sh "$RUNNER_TEMP/ca"
"""
CA_SCRIPT = f"""#!/usr/bin/env bash
set -euo pipefail

# Pinned by hash.
name={CA_NAME}
sha256={CA_HASH}

bundle=$folder/$name
echo "$sha256  $bundle" | sha256sum -c - >/dev/null
"""
TOOLCHAIN = "[other]\nchannel = 'nightly'\n[toolchain]\nchannel = '1.101.2' # stable\n"


def archive(action=ACTION, toolchain=TOOLCHAIN, revision=HEAD, extra=()):
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode="w:gz") as tar:
        for path, text in ((CA_PATH, action), ("rust-toolchain.toml", toolchain), *extra):
            data = text.encode("utf-8")
            member = tarfile.TarInfo(f"concord-{revision}/{path}")
            member.size = len(data)
            tar.addfile(member, io.BytesIO(data))
    return output.getvalue()


def script_archive(script=CA_SCRIPT, action=SCRIPT_ACTION):
    return archive(action=action, extra=((CA_SCRIPT_PATH, script),))


class UpdateCoreTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.lock = self.root / "core.lock.json"
        self.pubspec = self.root / "flutter/pubspec.yaml"
        self.pubspec.parent.mkdir()
        self.reset_files()
        self.replies = {}
        self.requests = []
        self.enterContext(patch.object(updater, "HTTPSConnection", side_effect=self.connection))
        self.getenv = self.enterContext(patch.object(updater.os, "getenv", return_value="offline-token"))

    def reset_files(self):
        self.lock.write_text(json.dumps(PIN), encoding="utf-8")
        self.pubspec.write_bytes(PUBSPEC)
        for path in (self.lock, self.pubspec):
            os.utime(path, (1_700_000_000, 1_700_000_000))

    def connection(self, host, timeout):
        connection = Mock()

        def request(method, path, headers):
            self.assertEqual(method, "GET")
            url = f"https://{host}{path}"
            self.requests.append((url, headers))
            self.assertIn(url, self.replies, f"Unexpected request to {url}")
            status, body = self.replies.pop(url)
            response = io.BytesIO(body)
            response.status = status
            connection.getresponse.return_value = response

        connection.request.side_effect = request
        return connection

    def reply(self, url, data, status=200):
        body = data if isinstance(data, bytes) else json.dumps(data).encode("utf-8")
        self.replies[url] = (status, body)

    def head(self, sha=HEAD):
        self.reply(REF, {"ref": "refs/heads/main", "object": {"type": "commit", "sha": sha}})

    def comparison(self, **fields):
        self.head()
        result = {
            "status": "ahead", "ahead_by": 3, "behind_by": 0,
            "base_commit": {"sha": BASE}, "merge_base_commit": {"sha": BASE},
        }
        self.reply(COMPARE, result | fields)

    def core_change(self):
        self.comparison(files=[{"filename": CA_PATH, "status": "modified"}])

    def snapshot(self):
        return {p.relative_to(self.root): (p.read_bytes(), p.stat().st_mtime_ns) if p.is_file() else None
                for p in self.root.rglob("*")}

    def run_update(self, code):
        stdout, stderr = io.StringIO(), io.StringIO()
        with redirect_stdout(stdout), redirect_stderr(stderr):
            actual = updater.main(self.root)
        self.assertEqual(actual, code, stderr.getvalue() + stdout.getvalue())
        self.assertFalse(self.replies, "Expected requests were not made")
        return stdout.getvalue() + stderr.getvalue()

    def unchanged(self, code):
        before = self.snapshot()
        output = self.run_update(code)
        self.assertEqual(before, self.snapshot())
        return output

    def test_same_head_needs_only_ref_and_preserves_files(self):
        self.getenv.return_value = None
        self.head(BASE)
        output = self.unchanged(0)
        self.assertIn(BASE, output)
        self.assertIn("0.3.1+6", output)
        self.assertEqual([url for url, _ in self.requests], [REF])
        self.assertNotIn("Authorization", self.requests[0][1])

    def test_cli_uses_the_checkout_containing_the_script(self):
        script = self.root / "tools/update-core.py"
        script.parent.mkdir()
        script.write_bytes(SCRIPT.read_bytes())
        before = self.snapshot()
        self.head(BASE)
        with (patch("http.client.HTTPSConnection", side_effect=self.connection),
              redirect_stdout(io.StringIO()), self.assertRaises(SystemExit) as exit_status):
            runpy.run_path(str(script), run_name="__main__")
        self.assertEqual(exit_status.exception.code, 0)
        self.assertFalse(self.replies)
        self.assertEqual(before, self.snapshot())

    def test_ca_action_updates_both_files_from_one_pinned_download(self):
        self.check_ca_update(archive(), CA_PATH)

    def test_ca_helper_pins_come_from_the_same_archive(self):
        self.check_ca_update(script_archive(), CA_SCRIPT_PATH)

    def check_ca_update(self, source, changed_path):
        self.comparison(files=[{"filename": changed_path, "status": "modified"}])
        self.reply(SOURCE, source)
        output = self.run_update(0)
        for value in (BASE, HEAD, "0.3.1+6", "0.3.2+7"):
            self.assertIn(value, output)
        self.assertEqual(json.loads(self.lock.read_bytes()), {
            "revision": HEAD, "sourceSha256": hashlib.sha256(source).hexdigest(),
            "caBundle": CA_NAME, "caSha256": CA_HASH, "rustToolchain": "1.101.2",
        })
        self.assertEqual(self.pubspec.read_bytes(), PUBSPEC.replace(b"0.3.1+6", b"0.3.2+7", 1))
        self.assertEqual([url for url, _ in self.requests], [REF, COMPARE, SOURCE])
        for _, headers in self.requests[:2]:
            self.assertEqual(headers["Authorization"], "Bearer offline-token")
        self.assertNotIn("Authorization", self.requests[2][1])
        self.assertEqual(self.getenv.call_count, 2)
        self.head()
        self.unchanged(0)

    def test_complete_docs_only_comparison_preserves_files(self):
        files = [{"status": "modified", "filename": f"docs/{i}.md"} for i in range(295)]
        files.extend([
            {"status": "renamed", "previous_filename": "docs/old.md", "filename": "docs/new.md"},
            {"status": "modified", "filename": "README.md"},
            {"status": "modified", "filename": ".github/ISSUE_TEMPLATE/bug.yml"},
            {"status": "added", "filename": ".agents/rules.md"},
        ])
        self.comparison(files=files)
        self.unchanged(0)
        self.assertEqual([url for url, _ in self.requests], [REF, COMPARE])

    def test_diverged_history_builds_even_if_merge_base_diff_only_shows_docs(self):
        self.comparison(
            status="diverged", behind_by=148, merge_base_commit={"sha": "3" * 40},
            files=[{"filename": "docs/guide.md", "status": "modified"}],
        )
        self.reply(SOURCE, archive())
        output = self.run_update(0)
        self.assertIn("Upstream history diverged", output)
        self.assertEqual(json.loads(self.lock.read_bytes())["revision"], HEAD)
        self.assertEqual(self.pubspec.read_bytes(), PUBSPEC.replace(b"0.3.1+6", b"0.3.2+7", 1))

    def test_incomplete_evidence_and_build_paths_trigger_updates(self):
        docs = {"status": "modified", "filename": "docs/guide.md"}
        cases = {
            "300 changed files": {"files": [docs | {"filename": f"docs/{i}.md"} for i in range(300)]},
            "absent list": {}, "empty list": {"files": []},
            "code renamed to docs": {"files": [docs | {"status": "renamed", "previous_filename": "crates/lib.rs"}]},
            "docs renamed to code": {"files": [{"status": "renamed", "previous_filename": "README.md", "filename": "build.rs"}]},
            "unknown rename source": {"files": [docs | {"status": "renamed"}]},
            "archive attributes": {"files": [docs | {"filename": ".gitattributes"}]},
            "vendored input": {"files": [docs | {"filename": "vendor/example/README.md"}]},
        }
        for label, fields in cases.items():
            with self.subTest(label):
                self.reset_files()
                self.comparison(**fields)
                self.reply(SOURCE, archive())
                self.run_update(0)
                self.assertEqual(json.loads(self.lock.read_bytes())["revision"], HEAD)

    def test_rollback_preserves_the_pinned_revision(self):
        self.comparison(status="behind", ahead_by=0, behind_by=1, merge_base_commit={"sha": HEAD})
        self.assertIn("is behind the pinned revision", self.unchanged(1))

    def test_inconsistent_comparisons_fail(self):
        for fields in ({"status": "diverged", "merge_base_commit": {"sha": "3" * 40}},
                       {"status": "diverged", "behind_by": 1, "merge_base_commit": {"sha": HEAD}},
                       {"status": "diverged", "behind_by": 1, "merge_base_commit": {"sha": "invalid"}},
                       {"status": "identical"},
                       {"merge_base_commit": {"sha": HEAD}}, {"base_commit": {"sha": HEAD}},
                       {"behind_by": 1}, {"ahead_by": 0}, {"files": "unexpected"}):
            with self.subTest(fields):
                self.comparison(**fields)
                self.unchanged(1)

    def test_http_errors_redirects_and_invalid_api_data_fail(self):
        self.reply(REF, b"rate limited", 403)
        self.assertIn("403", self.unchanged(1))
        self.head("abc")
        self.unchanged(1)
        self.head()
        self.reply(COMPARE, b"<!doctype html>")
        self.unchanged(1)
        self.reply(REF, b"moved", 302)
        self.assertIn("302", self.unchanged(1))
        self.core_change()
        self.reply(SOURCE, b"unavailable", 503)
        self.assertIn("503", self.unchanged(1))

    def test_invalid_local_contract_and_version_overflow_fail(self):
        for version in (b"version: 0.3.1", b"version: 0.03.1+6", b"version: 0.3.1+0",
                        b"version: 0.3.1+6\nversion: invalid", b"version: 0.3.1+2147483648"):
            with self.subTest(version):
                self.pubspec.write_bytes(version)
                self.unchanged(1)
        self.pubspec.write_bytes(b"version: 0.3.1+2147483647\n")
        self.core_change()
        self.unchanged(1)
        self.reset_files()
        self.lock.write_text(json.dumps(PIN | {"sourceSha256": "bad"}), encoding="utf-8")
        self.unchanged(1)

    def test_invalid_archive_or_pin_data_preserves_files(self):
        split_env = ACTION.replace("        CA_BUNDLE_SHA256:", "    - name: Other step\n      env:\n        CA_BUNDLE_SHA256:", 1)
        helper_step = '    - name: Install CA\n      run: bash tool/fetch_ca_bundle.sh "$RUNNER_TEMP/ca"\n'
        cases = {
            "corrupt archive": b"invalid",
            "missing gzip trailer": archive()[:-8],
            "CA pins in separate steps": archive(action=split_env),
            "wrong archive root": archive(revision=BASE),
            "duplicate member": archive(extra=((CA_PATH, ACTION),)),
            "impossible CA date": archive(action=ACTION.replace(CA_NAME, "cacert-2026-02-30.pem")),
            "nonliteral CA": archive(action=ACTION.replace(CA_NAME, "${{ env.CERT_FILE }}")),
            "bad CA hash": archive(action=ACTION.replace(CA_HASH, "0" * 63)),
            "duplicate pin": archive(action=ACTION.replace("      run: |", f"        CA_BUNDLE: {CA_NAME}\n      run: |")),
            "shell text only": archive(action=ACTION.replace("      env:", "      run: |")),
            "missing helper": archive(action=SCRIPT_ACTION),
            "duplicate helper": archive(action=SCRIPT_ACTION, extra=((CA_SCRIPT_PATH, CA_SCRIPT),) * 2),
            "cache reference only": script_archive(action=SCRIPT_ACTION.replace("run: bash", "run: echo")),
            "env and helper": script_archive(action=ACTION + helper_step),
            "multiple helper calls": script_archive(action=SCRIPT_ACTION + helper_step),
            "missing helper hash": script_archive(f"name={CA_NAME}\n"),
            "duplicate helper hash": script_archive(CA_SCRIPT + f"sha256={CA_HASH}\n"),
            "dynamic helper name": script_archive(CA_SCRIPT.replace(CA_NAME, "$(get_name)")),
            "impossible helper date": script_archive(CA_SCRIPT.replace(CA_NAME, "cacert-2026-02-30.pem")),
            "short helper hash": script_archive(CA_SCRIPT.replace(CA_HASH, CA_HASH[:-1])),
            "assignments in heredoc": script_archive("cat <<EOF\n" + CA_SCRIPT + "EOF\n"),
            "floating Rust": archive(toolchain="[toolchain]\nchannel = 'stable'"),
            "prerelease Rust": archive(toolchain="[toolchain]\nchannel = '1.101.2-beta.1'"),
            "wrong TOML table": archive(toolchain="[other]\nchannel = '1.101.2'"),
            "invalid TOML": archive(toolchain="[toolchain\n"),
        }
        for label, source in cases.items():
            with self.subTest(label):
                self.core_change()
                self.reply(SOURCE, source)
                self.unchanged(1)

    def test_failed_second_replace_restores_first_file(self):
        replace = os.replace

        def locked_pubspec(src, dst):
            if dst == self.pubspec:
                raise PermissionError("pubspec is locked")
            replace(src, dst)

        self.core_change()
        self.reply(SOURCE, archive())
        with patch.object(updater.os, "replace", side_effect=locked_pubspec):
            self.assertIn("pubspec is locked", self.unchanged(1))


if __name__ == "__main__":
    unittest.main()
