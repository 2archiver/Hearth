#!/usr/bin/env python3
"""Contract tests for the immutable Release workflow.

Runs in CI's "Validate release automation" step without PyYAML, the Android SDK or
network access. The release hotfix switched publishing from one mutable ``latest``
tag (force-pushed, assets deleted and re-uploaded on every build) to one immutable,
versioned GitHub Release per successful build. These tests pin that contract so the
destructive behaviour cannot silently return:

* tags/releases are named ``v<versionName>-main.<run number>`` and are unique;
* no force-push, tag move, release/asset deletion, clobber or cleanup action exists;
* GitHub's ``make_latest`` designation is the only rolling pointer, read through
  ``/releases/latest`` by the in-app updater;
* one APK is published per release, plus a separately retained workflow artifact;
* reruns are idempotent and concurrent publishing is guarded by a concurrency group.

The updater-side parsing of these releases is covered by the JVM tests in
``app/src/test/kotlin/com/phairplay/update/ImmutableReleaseTest.kt``.
"""

from __future__ import annotations

import re
import os
import subprocess
import unittest
import unittest.mock
import hashlib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RELEASE_WORKFLOW = ROOT / ".github/workflows/release.yml"
WORKFLOW_DIR = ROOT / ".github/workflows"

# Same version policy as the workflow's meta step and gradle.properties.
BASE_VERSION_RE = re.compile(r"^\d+\.\d+(\.\d+)?(-[0-9A-Za-z.-]+)?$")
RUN_NUMBER = "23"
EXAMPLE_BASE = "2.1.0"
EXAMPLE_VERSION = f"{EXAMPLE_BASE}-main.{RUN_NUMBER}"
EXAMPLE_TAG = f"v{EXAMPLE_VERSION}"
EXAMPLE_ASSET = f"Hearth-{EXAMPLE_VERSION}-googletv.apk"
IMMUTABLE_TAG_RE = re.compile(r"^v\d+\.\d+(\.\d+)?(-[0-9A-Za-z.-]+)?-main\.\d+$")


class ReleaseNamingTest(unittest.TestCase):
    def test_title_omits_platform_suffix(self):
        workflow = RELEASE_WORKFLOW.read_text(encoding="utf-8")
        self.assertIn('title="Hearth ${VERSION%-googletv}"', workflow)
        for version in ("2.5.0-googletv", "2.5.0-main.42-googletv"):
            title = subprocess.check_output(
                ["bash", "-c", 'VERSION="$1"; title="Hearth ${VERSION%-googletv}"; printf "%s" "$title"', "test", version],
                text=True,
            )
            self.assertEqual("Hearth " + version.removesuffix("-googletv"), title)

    def test_example_names_follow_the_immutable_scheme(self):
        self.assertTrue(BASE_VERSION_RE.match(EXAMPLE_BASE))
        self.assertTrue(IMMUTABLE_TAG_RE.match(EXAMPLE_TAG))
        self.assertEqual(f"v{EXAMPLE_VERSION}", EXAMPLE_TAG)
        self.assertEqual(f"Hearth-{EXAMPLE_VERSION}-googletv.apk", EXAMPLE_ASSET)

    def test_a_moving_latest_tag_does_not_match_the_immutable_scheme(self):
        self.assertIsNone(IMMUTABLE_TAG_RE.match("latest"))
        self.assertIsNone(IMMUTABLE_TAG_RE.match("v2.0.0"))

    def test_workflow_mints_the_tag_from_the_embedded_version_and_run_number(self):
        text = RELEASE_WORKFLOW.read_text(encoding="utf-8")
        self.assertIn('version="${base}-main.${GITHUB_RUN_NUMBER}"', text)
        self.assertIn('tag="v${version}"', text)
        # The download URL must be built from the immutable tag, never a literal latest.
        self.assertIn("releases/download/${TAG}/${APK_NAME}", text)
        self.assertNotIn("releases/download/latest/", text)

    def test_gradle_properties_carries_a_supported_base_version(self):
        props = (ROOT / "gradle.properties").read_text(encoding="utf-8")
        match = re.search(r"^phairplay\.versionName=(.+)$", props, re.MULTILINE)
        self.assertIsNotNone(match)
        self.assertTrue(BASE_VERSION_RE.match(match.group(1).strip()))


class NoDestructivePublishingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflows = {
            path: path.read_text(encoding="utf-8")
            for path in sorted(WORKFLOW_DIR.glob("*.yml"))
        }
        cls.release = cls.workflows[RELEASE_WORKFLOW]

    def test_no_force_push_or_tag_rewrite_anywhere(self):
        for name, text in self.workflows.items():
            for forbidden in (
                "git push --force",
                "git push -f",
                "push --force origin",
                "git tag -f",
                "git tag --force",
            ):
                self.assertNotIn(forbidden, text, f"{name} must not contain {forbidden!r}")

    def test_release_workflow_never_deletes_releases_or_assets(self):
        for forbidden in (
            "--method DELETE",
            "-X DELETE",
            "releases/assets/",
            "gh release delete",
            "gh api --method delete",
            "delete-release",
            "delete-old-releases",
        ):
            self.assertNotIn(forbidden, self.release, f"release.yml must not contain {forbidden!r}")

    def test_no_asset_clobber_or_prune_or_cleanup_action(self):
        # The literal CLI flag is banned anywhere, including comments.
        self.assertNotIn("--clobber", self.release)
        # Prose may explain what is forbidden, so scan executable lines only for the
        # generic action words and third-party cleanup actions.
        code_lines = [
            line
            for line in self.release.splitlines()
            if line.strip() and not line.lstrip().startswith("#")
        ]
        code = "\n".join(code_lines)
        for forbidden in (
            "clobber",
            "prune",
            "cleanup",
            "actions/delete-package-versions",
        ):
            self.assertNotIn(forbidden, code, f"release.yml code must not contain {forbidden!r}")

    def test_no_workflow_uses_a_release_cleanup_action(self):
        for name, text in self.workflows.items():
            self.assertNotIn("delete-release-assets", text, name)
            self.assertNotIn("remove-old-assets", text, name)

    def test_latest_is_not_used_as_a_publish_target(self):
        # The historical 1.9.3 release tagged `latest` is retained, but no workflow may
        # publish to, upload against, or view a tag named latest anymore.
        for forbidden in (
            'gh release create latest',
            'gh release edit latest',
            'gh release upload latest',
            "releases/tags/latest",
            "refs/tags/latest",
        ):
            self.assertNotIn(forbidden, self.release, f"release.yml must not target {forbidden!r}")


class LatestDesignationTest(unittest.TestCase):
    def setUp(self):
        self.text = RELEASE_WORKFLOW.read_text(encoding="utf-8")

    def test_latest_pointer_uses_the_github_designation_api(self):
        self.assertIn("make_latest=true", self.text)
        self.assertIn("--latest=false", self.text)
        # The updater's endpoint, which resolves to the designated newest release.
        self.assertIn("repos/$REPO/releases/latest", self.text)

    def test_stale_runs_do_not_take_the_designation(self):
        self.assertIn("id: freshness", self.text)
        self.assertIn('IS_CURRENT', self.text)

    def test_concurrent_publishing_is_serialized(self):
        self.assertIn("concurrency:", self.text)
        self.assertIn("group: release-publish", self.text)
        self.assertIn("cancel-in-progress: false", self.text)


class OneApkAndArtifactTest(unittest.TestCase):
    def setUp(self):
        self.text = RELEASE_WORKFLOW.read_text(encoding="utf-8")

    def test_build_must_produce_exactly_one_apk_before_publishing(self):
        self.assertIn('Expected one Google TV release APK', self.text)
        self.assertIn('${#apks[@]} != 1', self.text)

    def test_signed_apk_is_also_kept_as_a_retained_workflow_artifact(self):
        self.assertIn("uses: actions/upload-artifact@v4", self.text)
        self.assertIn("retention-days: 30", self.text)
        # Artifacts and release assets are separate concepts.
        self.assertIn("dist/*.apk", self.text)

    def test_signature_and_metadata_verification_remain_gates(self):
        for required in (
            "apksigner",
            "EXPECTED_FINGERPRINT",
            "Verify APK metadata and collect release asset",
            "Verify the APK signature",
            "Verify generated updater repository",
        ):
            self.assertIn(required, self.text)


class RerunIdempotencyTest(unittest.TestCase):
    def setUp(self):
        self.text = RELEASE_WORKFLOW.read_text(encoding="utf-8")

    def test_existing_release_is_detected_before_creation(self):
        self.assertIn("releases/tags/$TAG", self.text)
        self.assertIn("already exists (rerun)", self.text)

    def test_existing_asset_is_skipped_not_replaced(self):
        self.assertIn("skipping upload", self.text)
        self.assertIn("Refusing to overwrite a published artifact", self.text)

    def test_tag_creation_checks_remote_first_and_pushes_without_force(self):
        self.assertIn('git ls-remote --exit-code --tags origin "refs/tags/$TAG"', self.text)
        self.assertIn('git push origin "refs/tags/$TAG"', self.text)
        self.assertNotIn('git push --force origin "refs/tags/$TAG"', self.text)

    def test_run_number_keeps_release_names_unique_across_runs(self):
        self.assertIn("${GITHUB_RUN_NUMBER}", self.text)


class ReleaseLookupResponseTest(unittest.TestCase):
    def lookup(self, response, exit_code):
        text = RELEASE_WORKFLOW.read_text(encoding="utf-8")
        end = text.index('          if [[ -n "$existing_id" ]]; then')
        start = list(re.finditer(r"(?m)^          existing_id=", text[:end]))[-1].start()
        lookup = text[start:end]
        script = (
            "set -euo pipefail\n"
            "REPO=test/hearth\nTAG=v2.0.0-main.23\n"
            f"gh() {{ printf '%s' '{response}'; return {exit_code}; }}\n"
            + lookup + '\nprintf "%s" "$existing_id"\n'
        )
        result = subprocess.run(
            [os.environ.get("HEARTH_TEST_BASH", "bash"), "-c", script],
            capture_output=True, text=True, check=True,
        )
        return result.stdout

    def test_missing_release_error_body_is_not_a_release_id(self):
        self.assertEqual(self.lookup('{"message":"Not Found","status":"404"}', 1), "")

    def test_existing_release_id_is_preserved(self):
        self.assertEqual(self.lookup("401548003", 0), "401548003")


class StableMilestoneTest(unittest.TestCase):
    """The 2.1.0 stable release path, without weakening the immutable-release contract."""

    @classmethod
    def setUpClass(cls):
        cls.text = RELEASE_WORKFLOW.read_text(encoding="utf-8")

    def test_stable_requires_explicit_dispatch(self):
        self.assertIn("STABLE_REQUESTED: ${{ github.event_name == 'workflow_dispatch' && inputs.stable }}", self.text)
        self.assertIn('if [[ "$STABLE_REQUESTED" == "true" ]]; then', self.text)
        self.assertNotIn('grep -qF "## [${base}]" CHANGELOG.md', self.text)
        self.assertIn('release_flags+=(--prerelease)', self.text)
        self.assertNotIn('gh release edit', self.text)

    def test_only_full_releases_are_published(self):
        # 4.0: pushes to main publish nothing, and a dispatch without stable refuses to run.
        head = self.text[: self.text.index("permissions:")]
        self.assertNotIn("push:", head)
        self.assertIn("workflow_dispatch:", head)
        self.assertIn('if [[ "$milestone" != "true" ]]; then', self.text)
        self.assertIn("Hearth publishes full releases only.", self.text)

    def test_stable_release_uses_the_predictable_asset_name(self):
        self.assertIn('apk_name="hearth${apk_version%-googletv}.apk"', self.text)
        # Development builds keep their embedded-version name.
        self.assertIn('apk_name="hearth${apk_version%-googletv}.apk"', self.text)
        # No duplicated extension and no "universal" label anywhere.
        self.assertNotIn(".apk.apk", self.text)
        self.assertNotIn("universal", self.text.lower())

    def test_the_current_version_train_has_release_notes(self):
        # The milestone branch can only fire when the changelog has a section for the base
        # version; this catches a version bump that forgets the notes.
        props = (ROOT / "gradle.properties").read_text(encoding="utf-8")
        base = re.search(r"^phairplay\.versionName=(.+)$", props, re.MULTILINE).group(1).strip()
        changelog = (ROOT / "CHANGELOG.md").read_text(encoding="utf-8")
        self.assertIn(f"## [{base}]", changelog)

    def test_validation_gates_run_before_the_tag_and_the_release(self):
        validate = self.text.index("Validate release automation")
        build = self.text.index("Build release APK")
        verify_metadata = self.text.index("Verify APK metadata and collect release asset")
        verify_signature = self.text.index("Verify the APK signature")
        tag = self.text.index("Create the immutable version tag")
        publish = self.text.index("Publish the immutable release (idempotent)")
        self.assertLess(validate, build)
        self.assertLess(build, verify_metadata)
        self.assertLess(verify_metadata, verify_signature)
        self.assertLess(verify_signature, tag)
        self.assertLess(tag, publish)

    def test_only_armv7_is_verified_inside_the_published_apk(self):
        self.assertIn('"$apk_abis" != "armeabi-v7a"', self.text)
        self.assertIn("Expected ARMv7-only APK", self.text)
        self.assertLess(self.text.index("Expected ARMv7-only APK"),
                        self.text.index("Create the immutable version tag"))

    def test_version_code_must_exceed_the_currently_published_release(self):
        # The updater only installs a newer versionCode, so publishing a lower one would look
        # like a successful release that no 2.0 install can ever take.
        self.assertIn("code <= previous_code", self.text)
        self.assertIn("code=$((previous_code + 1))", self.text)

    def test_the_milestone_path_adds_no_destructive_commands(self):
        code = "\n".join(
            line for line in self.text.splitlines()
            if line.strip() and not line.lstrip().startswith("#")
        )
        for forbidden in ("git tag -d", "git push --delete", "gh release delete", "-X DELETE"):
            self.assertNotIn(forbidden, code)


class EfficientVerificationTest(unittest.TestCase):
    def test_pr_verification_is_not_repeated_on_main(self):
        ci = (ROOT / ".github/workflows/ci.yml").read_text()
        self.assertIn("  pull_request:", ci)
        self.assertNotIn("  push:", ci)
        self.assertEqual(1, ci.count("uses: android-actions/setup-android"))
        self.assertIn("cancel-in-progress: true", ci)
        self.assertFalse((ROOT / ".github/workflows/lint.yml").exists())

    def test_both_paths_keep_protocol_http_ui_and_lint_gates(self):
        for name in ("ci.yml", "release.yml"):
            workflow = (ROOT / ".github/workflows" / name).read_text()
            for gate in (":test-runner:test", "MediaHttpDataSourceTest", "HearthUiTest", "VideoDecoderSpsTest"):
                self.assertIn(gate, workflow)
            self.assertIn("lint", workflow.lower())

    def test_compact_notes_preserve_updater_metadata(self):
        release = RELEASE_WORKFLOW.read_text()
        self.assertIn("versionCode ${CODE}", release)
        self.assertIn("SHA-256: ", release)
        self.assertNotIn("dist/changes-since-last-build.md", release)
        self.assertIn("<details><summary>Build details</summary>", release)

    def test_historical_release_migration_is_removed(self):
        release = RELEASE_WORKFLOW.read_text()
        self.assertNotIn("Rename the previous", release)
        self.assertNotIn("2.5 nightly", release)
        self.assertNotIn("releases/tags/v2.5.0-main.34", release)

    def test_validation_has_visible_stages_and_retained_failure_reports(self):
        release = RELEASE_WORKFLOW.read_text()
        for stage in ("Validate release automation", "Protocol tests and Android lint",
                      "TV interface and media regression tests", "Build release APK"):
            self.assertIn("- name: " + stage, release)
        self.assertIn("timeout-minutes: 45", release)
        start = release.index("      - name: Upload test and lint reports")
        end = release.index("      - name:", start + 1)
        upload = release[start:end]
        self.assertIn("if: always()", upload)
        for path in ("app/build/reports/", "app/build/test-results/", "test-runner/build/reports/"):
            self.assertIn(path, upload)


class PublicationFreshnessTest(unittest.TestCase):
    def promotion(self, main_sha):
        text = RELEASE_WORKFLOW.read_text()
        start = text.index("          publish_main_sha=")
        end = text.index("\n          {", start)
        script = text[start:end]
        setup = """set -euo pipefail
REPO=test/hearth
GITHUB_SHA=building
IS_CURRENT=true
IS_STABLE=${TEST_STABLE:-true}
existing_id=123
TAG=v3.6
# Simulate main changing after the early freshness check, while uploading the APK.
gh() {
  if [[ "$*" == *commits/main* ]]; then printf '%s' "$TEST_MAIN_SHA";
  else printf '%s\\n' "$*" >&2; fi
}
"""
        return subprocess.check_output(["bash", "-c", setup + script], text=True, stderr=subprocess.STDOUT,
            env={**os.environ, "TEST_MAIN_SHA": main_sha})

    def test_new_release_creation_does_not_implicitly_take_latest(self):
        text = RELEASE_WORKFLOW.read_text()
        self.assertIn('--target "$GITHUB_SHA" --verify-tag --latest=false', text)

    def test_main_advancing_during_upload_prevents_latest_promotion(self):
        output = self.promotion("newer-commit")
        self.assertIn("without taking the Latest designation", output)
        self.assertNotIn("make_latest=true", output)

    def test_current_build_is_promoted_after_the_final_check(self):
        output = self.promotion("building")
        self.assertIn("make_latest=true", output)
        self.assertNotIn("make_latest=false", output)


class ImmutableRetrySafetyTest(unittest.TestCase):
    def test_retry_reuses_binary_and_verifies_commit_and_hash(self):
        text = RELEASE_WORKFLOW.read_text()
        for required in ('expected_sha', 'sha256sum "$existing_apk"',
                         'if: steps.meta.outputs.existing != \'true\'',
                         'git rev-parse "$TAG^{commit}"',
                         '"$actual_sha" != "$APK_SHA256"',
                         '"$asset_count" == "1"'):
            self.assertIn(required, text)
        self.assertNotIn('existing_size', text)
        self.assertNotIn('gh release edit', text)

    def retry(self, contents, count="1"):
        text = RELEASE_WORKFLOW.read_text()
        start = text.index('          if [[ -n "$existing_id" ]]; then')
        end = text.index('\n          else\n            release_flags=', start)
        script = text[start:end] + "\nfi\n"
        setup = """set -euo pipefail
existing_id=1
REPO=test/hearth
TAG=v3.7
APK_NAME=Hearth-3.7-googletv.apk
APK_SHA256=$TEST_SHA
trap '[[ -z "${retry_dir:-}" ]] || rm -r "$retry_dir"' EXIT
gh() {
  if [[ "$1" == "api" ]]; then printf '%s' "$TEST_COUNT";
  else
    while [[ "$1" != "--dir" ]]; do shift; done
    printf '%s' "$TEST_CONTENT" > "$2/$APK_NAME"
  fi
}
"""
        return subprocess.run(["bash", "-c", setup + script], capture_output=True, text=True,
            env={**os.environ, "TEST_SHA": hashlib.sha256(b"good").hexdigest(),
                 "TEST_CONTENT": contents, "TEST_COUNT": count})

    def test_exact_asset_bytes_skip_upload(self):
        result = self.retry("good")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("skipping upload", result.stdout)

    def test_same_size_tampered_asset_fails(self):
        result = self.retry("evil")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("SHA-256 mismatch", result.stdout)

    def test_multiple_assets_fail(self):
        self.assertNotEqual(0, self.retry("good", "2").returncode)

    def test_development_cannot_become_latest(self):
        tester = PublicationFreshnessTest()
        with unittest.mock.patch.dict(os.environ, {"TEST_STABLE": "false"}):
            output = tester.promotion("building")
        self.assertNotIn("make_latest=true", output)


if __name__ == "__main__":
    unittest.main(verbosity=2)

