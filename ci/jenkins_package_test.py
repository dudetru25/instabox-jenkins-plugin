import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile


spec = importlib.util.spec_from_file_location("package_bridge", Path(__file__).with_name("jenkins-package.py"))
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)


class PackageTests(unittest.TestCase):
    def setUp(self):
        self.root = "https://jenkins.invalid"
        self.url = self.root + "/job/fixture/7/"
        self.admission = self.root + "/job/admission/buildWithParameters"
        self.sha = "1" * 40
        self.client = bridge.Jenkins(self.root, self.admission, "fixture:synthetic-token")
        self.build = {"building": False, "result": "SUCCESS",
                      "actions": [{"parameters": [{"name": "SOURCE_SHA", "value": self.sha}]}],
                      "artifacts": [{"relativePath": "target/instabox.hpi"}]}

    def package(self, build=None):
        output = io.BytesIO()
        with zipfile.ZipFile(output, "w") as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Short-Name: instabox\nPlugin-Version: 0.1.0-SNAPSHOT\n"
                             + ("" if build is None else "Implementation-Build: " + build + "\n"))
        return output.getvalue()

    def test_verified_package_has_checksum_and_uses_exact_native_artifact(self):
        package = self.package(self.sha)
        with tempfile.TemporaryDirectory() as directory, patch.object(
                self.client, "json", return_value=self.build), patch.object(
                self.client, "request", return_value=({}, package)) as request:
            output = Path(directory) / "package"
            self.client.collect(self.url, self.sha, output)
            request.assert_called_once_with(self.url + "artifact/target/instabox.hpi", limit=64 * 1024 * 1024)
            self.assertEqual(package, (output / "instabox.hpi").read_bytes())
            self.assertEqual(hashlib.sha256(package).hexdigest() + "  instabox.hpi\n",
                             (output / "instabox.hpi.sha256").read_text())

    def test_package_without_its_exact_source_build_is_not_collected(self):
        for build in (None, "2" * 40, self.sha[:12],
                      self.sha + "\nImplementation-Build: " + "2" * 40,
                      "2" * 40 + "\nImplementation-Build: " + self.sha,
                      self.sha + "\n suffix",
                      "2" * 40 + "\n\nName: fixture\nImplementation-Build: " + self.sha,
                      self.sha + "\nimplementation-build: " + "2" * 40):
            with self.subTest(build=build), tempfile.TemporaryDirectory() as directory, patch.object(
                    self.client, "json", return_value=self.build), patch.object(
                    self.client, "request", return_value=({}, self.package(build))):
                output = Path(directory) / "package"
                with self.assertRaises(bridge.PackageError):
                    self.client.collect(self.url, self.sha, output)
                self.assertFalse(output.exists())

    def test_failed_wrong_or_missing_source_never_downloads_a_package(self):
        for fields in ({"result": "FAILURE"}, {"building": True}, {"actions": []},
                       {"actions": [{"parameters": [{"name": "SOURCE_SHA", "value": "2" * 40}]}]},
                       {"artifacts": []}):
            with self.subTest(fields=fields), patch.object(self.client, "json", return_value=self.build | fields), patch.object(
                    self.client, "request") as request:
                with self.assertRaises(bridge.PackageError):
                    self.client.collect(self.url, self.sha, Path("unused-fixture-output"))
                request.assert_not_called()

    def test_foreign_or_non_native_status_url_never_receives_credentials(self):
        for url in ("https://other.invalid/job/fixture/7/", "http://jenkins.invalid/job/fixture/7/",
                    "https://jenkins.invalid.evil.invalid/job/fixture/7/",
                    self.root + "/job/fixture/lastSuccessfulBuild/", self.url + "?redirect=1"):
            with self.subTest(url=url), patch.object(self.client, "json") as request:
                with self.assertRaises(bridge.PackageError):
                    self.client.collect(url, self.sha, Path("unused-fixture-output"))
                request.assert_not_called()

    def test_uncertain_submission_is_not_retried(self):
        request = {"SOURCE_SHA": self.sha}
        for location in ("", "https://other.invalid/queue/item/1/", self.root + "/queue/item/not-an-id/"):
            with self.subTest(location=location), patch.object(
                    self.client, "request", return_value=({"Location": location}, b"")) as post:
                with self.assertRaises(bridge.PackageError):
                    self.client.submit(request)
                self.assertEqual(1, post.call_count)

    def test_missing_or_partial_credentials_fail_before_admission(self):
        for auth in ("", ":", "fixture:", ":synthetic-token", "fixture:token\n"):
            with self.subTest(auth=auth), self.assertRaises(bridge.PackageError):
                bridge.Jenkins(self.root, self.admission, auth)
        for client_id, client_secret in (("fixture-id", ""), ("", "synthetic-secret")):
            with patch.dict(bridge.os.environ, {"CF_ACCESS_CLIENT_ID": client_id,
                                               "CF_ACCESS_CLIENT_SECRET": client_secret}):
                with self.assertRaises(bridge.PackageError):
                    bridge.Jenkins(self.root, self.admission, "fixture:synthetic-token")

    def test_cancellation_targets_only_the_submitted_admission(self):
        queue = self.root + "/queue/item/11/"
        run = self.root + "/job/admission/8/"
        with patch.object(self.client, "json", return_value={"executable": {"url": run}}):
            self.assertEqual(run, self.client.queued_run(queue))
        with patch.object(self.client, "json", return_value={"executable": {"url": self.url}}):
            with self.assertRaises(bridge.PackageError):
                self.client.queued_run(queue)
        with patch.object(self.client, "json", return_value={"building": True}), patch.object(
                self.client, "request") as request:
            self.client.cancel(queue, run)
            request.assert_called_once_with(run + "stop", b"", cancellation=True)
        with patch.object(self.client, "request") as request:
            self.client.cancel(queue, None)
            request.assert_called_once_with(self.root + "/queue/cancelItem?id=11", b"", cancellation=True)

    def test_standard_build_needs_no_site_service_and_site_mode_is_explicit(self):
        for site in (False, True):
            environment = {"GITHUB_SHA": self.sha, "GITHUB_REPOSITORY": "fixture/project",
                "GITHUB_REF": "refs/heads/main", "JENKINS_URL": self.root,
                "JENKINS_AUTH": "fixture:synthetic-token", "JENKINS_JOB_URL": self.root + "/job/fixture/buildWithParameters"}
            if site:
                environment.update(JENKINS_USE_SITE_ADMISSION="true", JENKINS_ADMISSION_URL=self.admission,
                                   JENKINS_STATUS_CONTEXT="jenkins/fixture")
            with self.subTest(site=site), patch.dict(bridge.os.environ, environment, clear=True), patch.object(
                    bridge, "Jenkins") as factory, patch.object(bridge, "commit_status") as status:
                client = factory.return_value
                client.submit.return_value = self.root + "/queue/item/11/"
                client.queued_run.return_value = self.url
                client.json.return_value = {"building": False, "result": "SUCCESS"}
                status.side_effect = [None, {"id": 1, "state": "success", "target_url": self.url}]
                bridge.main()
                factory.assert_called_once_with(self.root, self.admission if site else environment["JENKINS_JOB_URL"],
                                                environment["JENKINS_AUTH"])
                if site:
                    parameters = client.submit.call_args.args[0]
                    self.assertEqual({"version": 1, "repository": "https://github.com/fixture/project.git",
                                      "branch": "main", "sourceSha": self.sha, "lane": "check"},
                                     json.loads(parameters["REQUEST"]))
                    self.assertEqual(2, status.call_count)
                else:
                    client.submit.assert_called_once_with({"SOURCE_SHA": self.sha})
                    status.assert_not_called()
                client.collect.assert_called_once_with(self.url, self.sha, Path("package"))
                client.cancel.assert_not_called()


if __name__ == "__main__":
    unittest.main()
