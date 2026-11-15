import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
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

    def test_site_collector_observes_pending_primary_without_producing_or_canceling(self):
        pending = {"id": 1, "state": "pending", "target_url": self.url, "creator": {"id": 7}}
        success = {"id": 2, "state": "success", "target_url": self.url, "creator": {"id": 7}}
        environment = {"GITHUB_SHA": self.sha, "GITHUB_REPOSITORY": "fixture/project",
            "GITHUB_EVENT_NAME": "workflow_dispatch",
            "GITHUB_REF": "refs/heads/main", "JENKINS_URL": self.root,
            "JENKINS_AUTH": "fixture:synthetic-token", "JENKINS_USE_SITE_ADMISSION": "true",
            "JENKINS_STATUS_CONTEXT": "jenkins/fixture", "JENKINS_REPORTER_ID": "7"}
        for statuses in ([pending, pending, success], [None, pending, success], [success]):
            with self.subTest(statuses=statuses), tempfile.TemporaryDirectory() as directory:
                output = Path(directory) / "package"
                package = self.package(self.sha)
                with patch.dict(bridge.os.environ, environment, clear=True), patch.object(
                        bridge, "Jenkins", return_value=self.client), patch.object(
                        bridge, "commit_status", side_effect=statuses) as status, patch.object(
                        bridge.time, "sleep"), patch.object(bridge, "Path", return_value=output), patch.object(
                        self.client, "submit") as submit, patch.object(self.client, "cancel") as cancel, patch.object(
                        self.client, "json", return_value=self.build), patch.object(
                        self.client, "request", return_value=({}, package)) as request:
                    bridge.main()
                submit.assert_not_called()
                cancel.assert_not_called()
                request.assert_called_once_with(self.url + "artifact/target/instabox.hpi", limit=64 * 1024 * 1024)
                self.assertEqual(len(statuses), status.call_count)
                self.assertEqual(package, (output / "instabox.hpi").read_bytes())
                self.assertEqual(hashlib.sha256(package).hexdigest() + "  instabox.hpi\n",
                                 (output / "instabox.hpi.sha256").read_text())

    def test_manual_build_uses_trigger_identity_and_collects_with_readonly_identity(self):
        environment = {"GITHUB_SHA": self.sha, "GITHUB_REPOSITORY": "fixture/project",
            "GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_REF": "refs/heads/main",
            "JENKINS_URL": self.root, "JENKINS_AUTH": "reader:synthetic-read-token",
            "JENKINS_TRIGGER_USER": "trigger", "JENKINS_TRIGGER_TOKEN": "synthetic-trigger-token",
            "JENKINS_JOB_URL": self.admission}
        for result in ("SUCCESS", "FAILURE"):
            reader, producer = Mock(), Mock()
            producer.submit.return_value = self.root + "/queue/item/11/"
            producer.queued_run.return_value = self.url
            producer.json.return_value = {"building": False, "result": result}
            with self.subTest(result=result), patch.dict(bridge.os.environ, environment, clear=True), patch.object(
                    bridge, "Jenkins", side_effect=[reader, producer]) as factory, patch.object(
                    bridge, "commit_status") as status:
                if result == "SUCCESS":
                    bridge.main()
                    reader.collect.assert_called_once_with(self.url, self.sha, Path("package"))
                    producer.cancel.assert_not_called()
                else:
                    with self.assertRaisesRegex(bridge.PackageError, "jenkins_check_failed"):
                        bridge.main()
                    reader.collect.assert_not_called()
                    producer.cancel.assert_called_once_with(producer.submit.return_value, self.url)
                self.assertEqual([(self.root, None, environment["JENKINS_AUTH"]),
                                  (self.root, self.admission, "trigger:synthetic-trigger-token")],
                                 [call.args for call in factory.call_args_list])
                producer.submit.assert_called_once_with({"SOURCE_SHA": self.sha})
                reader.submit.assert_not_called()
                reader.cancel.assert_not_called()
                status.assert_not_called()

    def test_observer_failure_timeout_and_interruption_never_submit_or_cancel(self):
        environment = {"GITHUB_SHA": self.sha, "GITHUB_REPOSITORY": "fixture/project",
            "GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_REF": "refs/heads/main",
            "JENKINS_URL": self.root, "JENKINS_AUTH": "reader:synthetic-token",
            "JENKINS_USE_SITE_ADMISSION": "true", "JENKINS_STATUS_CONTEXT": "jenkins/fixture",
            "JENKINS_REPORTER_ID": "7"}
        for state in (None, "pending", "failure", "error", "unknown", "interrupted"):
            status = {"state": state, "target_url": self.url, "creator": {"id": 7}} if state else None
            with self.subTest(state=state), patch.dict(bridge.os.environ, environment, clear=True), patch.object(
                    bridge, "Jenkins") as factory, patch.object(bridge, "commit_status", return_value=status), patch.object(
                    bridge.time, "monotonic", side_effect=[0, 0, 5401]), patch.object(
                    bridge.time, "sleep", side_effect=InterruptedError if state == "interrupted" else None):
                if state == "interrupted":
                    # Interrupt while the primary is still pending.
                    status["state"] = "pending"
                with self.assertRaises((bridge.PackageError, InterruptedError)):
                    bridge.main()
                factory.return_value.submit.assert_not_called()
                factory.return_value.cancel.assert_not_called()
                factory.return_value.collect.assert_not_called()

    def test_automatic_collection_requires_trusted_current_main_status_and_uses_event_sha(self):
        event = {"sha": self.sha, "state": "success", "context": "jenkins/fixture", "sender": {"id": 7},
                 "repository": {"full_name": "fixture/project", "default_branch": "main"}}
        for defect in (None, "sender", "context", "state", "repository", "default_branch", "stale", "reporter", "missing_reporter"):
            payload = json.loads(json.dumps(event))
            if defect in ("sender", "context", "state"):
                payload[defect] = {"id": 8} if defect == "sender" else "wrong"
            if defect in ("repository", "default_branch"):
                payload["repository"]["full_name" if defect == "repository" else "default_branch"] = "wrong"
            with self.subTest(defect=defect), tempfile.TemporaryDirectory() as directory:
                event_path = Path(directory) / "event.json"
                event_path.write_text(json.dumps(payload), encoding="utf-8")
                environment = {"GITHUB_SHA": "2" * 40, "GITHUB_REPOSITORY": "fixture/project",
                    "GITHUB_EVENT_NAME": "status", "GITHUB_EVENT_PATH": str(event_path),
                    "GITHUB_REF": "refs/heads/main", "JENKINS_URL": self.root,
                    "JENKINS_AUTH": "reader:synthetic-token", "JENKINS_STATUS_CONTEXT": "jenkins/fixture",
                    "JENKINS_REPORTER_ID": "" if defect == "missing_reporter" else "7"}
                status = {"state": "success", "target_url": self.url,
                          "creator": {"id": 8 if defect == "reporter" else 7}}
                with patch.dict(bridge.os.environ, environment, clear=True), patch.object(
                        bridge, "Jenkins") as factory, patch.object(bridge, "github_json", return_value={
                            "commit": {"sha": "2" * 40 if defect == "stale" else self.sha}}), patch.object(
                        bridge, "commit_status", return_value=status) as current:
                    if defect:
                        with self.assertRaises(bridge.PackageError):
                            bridge.main()
                        factory.return_value.collect.assert_not_called()
                    else:
                        bridge.main()
                        factory.assert_called_once_with(self.root, None, environment["JENKINS_AUTH"])
                        current.assert_called_once_with("fixture/project", self.sha, "jenkins/fixture")
                        factory.return_value.collect.assert_called_once_with(self.url, self.sha, Path("package"))
                    factory.return_value.submit.assert_not_called()
                    factory.return_value.cancel.assert_not_called()

    def test_readonly_client_rejects_posts_and_cancellation_before_any_network_call(self):
        reader = bridge.Jenkins(self.root, None, "reader:synthetic-read-token")
        with patch.object(reader.opener, "open") as network:
            for operation in (lambda: reader.submit({"SOURCE_SHA": self.sha}),
                              lambda: reader.request(self.admission, b""),
                              lambda: reader.cancel(self.root + "/queue/item/11/", self.url)):
                with self.assertRaises(bridge.PackageError):
                    operation()
            network.assert_not_called()


if __name__ == "__main__":
    unittest.main()
