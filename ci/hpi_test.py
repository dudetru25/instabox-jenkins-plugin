import hashlib
import io
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from hpi import PackageError, package, validate_hpi
import prerelease
import release


class PackageTests(unittest.TestCase):
    sha = "1" * 40
    origin = "https://github.com/fixture/instabox-jenkins-plugin.git"

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.hpi = self.root / "instabox.hpi"
        self.hpi.write_bytes(self.archive(self.sha))
        self.checksum = self.root / "instabox.hpi.sha256"
        self.report = self.root / "surefire-reports" / "TEST-fixture.xml"
        self.report.parent.mkdir()
        self.report.write_text('<testsuite failures="0" errors="0"><testcase/></testsuite>')

    def archive(self, sha, short_name="instabox", scm=None, version="1-SNAPSHOT"):
        output = io.BytesIO()
        with zipfile.ZipFile(output, "w") as archive:
            archive.writestr("WEB-INF/lib/instabox.jar", b"fixture")
            url = self.origin.removesuffix(".git")
            archive.writestr("META-INF/MANIFEST.MF", "Short-Name: " + short_name + "\n"
                             + f"Url: {url}\nPlugin-ScmUrl: {scm or url}\nPlugin-Version: {version}\n"
                             + ("" if sha is None else "Implementation-Build: " + sha + "\n"))
        return output.getvalue()

    def test_reject_parent_scm_and_private_build_identity(self):
        with self.assertRaisesRegex(PackageError, "hpi_scm_mismatch"):
            validate_hpi(self.archive(self.sha, scm="https://example.org/parent"), self.sha)
        with self.assertRaisesRegex(PackageError, "private_hpi_version"):
            validate_hpi(self.archive(self.sha, version="1-SNAPSHOT (private-12345678-builder)"), self.sha)

    def test_only_the_main_manifest_can_identify_the_approved_source(self):
        for build in (None, "2" * 40, self.sha[:12], self.sha + "\nImplementation-Build: " + "2" * 40,
                      "2" * 40 + "\nImplementation-Build: " + self.sha, self.sha + "\n suffix",
                      "2" * 40 + "\n\nName: fixture\nImplementation-Build: " + self.sha,
                      self.sha + "\nimplementation-build: " + "2" * 40):
            with self.subTest(build=build), self.assertRaises(PackageError):
                validate_hpi(self.archive(build), self.sha)
        with self.assertRaises(PackageError):
            validate_hpi(self.archive(self.sha, "unrelated"), self.sha)
        with self.assertRaises(zipfile.BadZipFile):
            validate_hpi(self.archive(self.sha)[:-10], self.sha)
        validate_hpi(self.archive(self.sha[:20] + "\r\n " + self.sha[20:]), self.sha)

    def test_missing_skipped_or_failed_tests_cannot_produce_a_checksum(self):
        self.report.unlink()
        for report in (None, '<testsuite failures="0" errors="0"><testcase><skipped/></testcase></testsuite>',
                       '<testsuite failures="1" errors="0"><testcase/></testsuite>',
                       '<testsuite failures="0" errors="0"><testcase><error/></testcase></testsuite>'):
            if report:
                self.report.write_text(report)
            with self.subTest(report=report), self.assertRaises(PackageError):
                package(self.root, self.sha, create=True)
            self.assertFalse(self.checksum.exists())

    def test_consumption_never_regenerates_or_repairs_an_archived_checksum(self):
        with self.assertRaises(PackageError):
            package(self.root, self.sha)
        files = package(self.root, self.sha, create=True)
        self.assertEqual(files, package(self.root, self.sha))
        self.assertEqual(hashlib.sha256(self.hpi.read_bytes()).hexdigest() + "  instabox.hpi\n",
                         self.checksum.read_text())
        for invalid in (b"", b"0" * 64 + b"  instabox.hpi\n", files[self.checksum.name] * 2):
            self.checksum.write_bytes(invalid)
            with self.assertRaises(PackageError):
                package(self.root, self.sha)
            self.assertEqual(invalid, self.checksum.read_bytes())

    def release(self, files):
        return {"tag_name": "build-" + self.sha, "prerelease": True, "draft": False, "assets": [
            {"name": name, "state": "uploaded", "size": len(data),
             "digest": "sha256:" + hashlib.sha256(data).hexdigest()} for name, data in files.items()]}

    def test_duplicate_completion_and_lost_create_response_publish_at_most_once(self):
        files = package(self.root, self.sha, create=True)
        release = self.release(files)
        ref = {"object": {"type": "commit", "sha": self.sha}}
        main = {"sha": self.sha}
        with patch.object(prerelease, "lookup", side_effect=[main, None, None, release, ref, main, release, ref]), \
                patch.object(prerelease, "gh", side_effect=subprocess.TimeoutExpired("gh", 1)) as create:
            for _ in range(2):
                prerelease.publish(self.root, self.sha, self.origin)
            create.assert_called_once()
            self.assertEqual(("release", "create", "build-" + self.sha), create.call_args.args[:3])
            self.assertIn("--prerelease", create.call_args.args)
        self.assertEqual(files, package(self.root, self.sha))

    def test_main_releases_are_regular_and_only_newer_versions_become_latest(self):
        repo = "fixture/instabox-jenkins-plugin"
        self.hpi.write_bytes(self.archive(self.sha, version=f"0.1.10 ({self.sha})"))
        files = package(self.root, self.sha, create=True)
        published = dict(self.release(files), tag_name="v0.1.10", prerelease=False)
        ref = {"object": {"type": "commit", "sha": self.sha}}
        for current, flag in ((None, "--latest"), ({"tag_name": "v0.1.9"}, "--latest"),
                              ({"tag_name": "v0.1.11"}, "--latest=false")):
            with self.subTest(current=current), patch.object(release, "lookup", return_value=current), \
                    patch.object(prerelease, "lookup", side_effect=[None, None, published, ref, published, ref]), \
                    patch.object(prerelease, "gh") as create:
                for _ in range(2):
                    release.publish(self.root, repo, self.sha, "0.1.10")
                create.assert_called_once()
                args = create.call_args.args
                self.assertEqual(("release", "create", "v0.1.10"), args[:3])
                self.assertEqual(self.sha, args[args.index("--target") + 1])
                self.assertIn(flag, args)
                self.assertNotIn("--prerelease", args)

    def test_main_release_rejects_a_different_package_version_before_publication(self):
        package(self.root, self.sha, create=True)
        with patch.object(prerelease, "gh") as gh, self.assertRaisesRegex(PackageError, "hpi_version_mismatch"):
            release.publish(self.root, "fixture/instabox-jenkins-plugin", self.sha, "0.1.1")
        gh.assert_not_called()

    def test_mismatched_release_or_dangling_tag_never_overwrites_existing_assets(self):
        release = self.release(package(self.root, self.sha, create=True))
        ref = {"object": {"type": "commit", "sha": self.sha}}
        for existing, tag in ((None, ref), (release, None), (release, {"object": {"type": "tag"}}),
                              (dict(release, prerelease=False), ref), (dict(release, draft=True), ref),
                              (dict(release, assets=[]), ref),
                              (dict(release, assets=[dict(a, digest="changed") for a in release["assets"]]), ref)):
            with self.subTest(existing=existing), patch.object(prerelease, "lookup",
                    side_effect=[{"sha": self.sha}, existing, tag]), patch.object(prerelease, "gh") as create:
                with self.assertRaises(PackageError):
                    prerelease.publish(self.root, self.sha, self.origin)
                create.assert_not_called()

    def test_wrong_sha_missing_checksum_and_stale_main_never_attempt_publication(self):
        package(self.root, self.sha, create=True)
        with patch.object(prerelease, "gh") as create, patch.object(prerelease, "lookup",
                return_value={"sha": "2" * 40}) as metadata:
            for sha, origin in ((self.sha, self.origin), ("3" * 40, self.origin), (self.sha, "invalid")):
                with self.assertRaises(PackageError):
                    prerelease.publish(self.root, sha, origin)
            self.checksum.unlink()
            with self.assertRaises(PackageError):
                prerelease.publish(self.root, self.sha, self.origin)
            metadata.assert_called_once()
            create.assert_not_called()

    def test_authorization_or_network_failure_cannot_be_mistaken_for_an_absent_release(self):
        with patch.object(prerelease, "gh", return_value=subprocess.CompletedProcess([], 1, "", "HTTP 403")):
            with self.assertRaises(PackageError):
                prerelease.lookup("fixture", optional=True)
