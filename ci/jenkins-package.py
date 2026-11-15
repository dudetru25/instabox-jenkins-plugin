#!/usr/bin/env python3
"""Collect a primary Jenkins check, or explicitly request a standard manual build."""
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import re
import signal
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile


class PackageError(Exception):
    pass


def require(condition, code):
    if not condition:
        raise PackageError(code)


def https_url(value, allow_query=False):
    parsed = urllib.parse.urlsplit(value)
    require(parsed.scheme == "https" and parsed.hostname and not parsed.username
            and not parsed.password and (allow_query or not parsed.query) and not parsed.fragment
            and parsed.port != 0, "invalid_https_url")
    return value


def child_url(root, value):
    https_url(value, allow_query=True)
    require(value.startswith(root.rstrip("/") + "/"), "unexpected_jenkins_url")
    return value


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, url):
        return None


def validate_hpi(package, sha):
    with zipfile.ZipFile(io.BytesIO(package)) as archive:
        require(archive.getinfo("META-INF/MANIFEST.MF").file_size <= 2 * 1024 * 1024,
                "hpi_manifest_too_large")
        manifest = archive.read("META-INF/MANIFEST.MF").decode()
        main = manifest.replace("\r\n", "\n").replace("\r", "\n").split("\n\n", 1)[0].replace("\n ", "")
        flags = re.MULTILINE | re.IGNORECASE
        require(re.findall(r"^Short-Name: (.*)$", main, flags) == ["instabox"], "unexpected_hpi")
        require(re.findall(r"^Implementation-Build: (.*)$", main, flags) == [sha], "hpi_source_mismatch")


class Jenkins:
    def __init__(self, root, submission, auth):
        self.root = https_url(root).rstrip("/")
        self.submission = child_url(self.root, submission) if submission is not None else None
        require(self.submission is None or self.submission.endswith("/buildWithParameters"), "invalid_submission_url")
        require(":" in auth and all(auth.split(":", 1)) and not any(c in auth for c in "\r\n\0"),
                "missing_jenkins_auth")
        self.auth = "Basic " + base64.b64encode(auth.encode()).decode()
        client_id = os.environ.get("CF_ACCESS_CLIENT_ID", "")
        client_secret = os.environ.get("CF_ACCESS_CLIENT_SECRET", "")
        require(bool(client_id) == bool(client_secret), "incomplete_access_credentials")
        self.access = {"CF-Access-Client-Id": client_id, "CF-Access-Client-Secret": client_secret} if client_id else {}
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def request(self, url, data=None, limit=2 * 1024 * 1024, cancellation=False):
        require(self.submission is not None or data is None, "readonly_jenkins_client")
        child_url(self.root, url)
        request = urllib.request.Request(url, data=data, headers={
            "Authorization": self.auth, "User-Agent": "Jenkins-Package-Collector/1.0", **self.access})
        try:
            response = self.opener.open(request, timeout=30)
        except urllib.error.HTTPError as error:
            if not (cancellation and error.code in (302, 303)):
                raise
            error.close()
            return {}, b""
        with response:
            body = response.read(limit + 1)
            require(len(body) <= limit, "jenkins_response_too_large")
            return response.headers, body

    def json(self, url):
        return json.loads(self.request(url)[1])

    def submit(self, parameters):
        require(self.submission is not None, "submission_not_configured")
        data = urllib.parse.urlencode(parameters).encode()
        headers, _ = self.request(self.submission, data)
        location = headers.get("Location", "")
        child_url(self.root, location)
        require(re.fullmatch(re.escape(self.root) + r"/queue/item/[1-9][0-9]*/", location),
                "uncertain_admission_requires_reconciliation")
        return location

    def queued_run(self, queue):
        require(self.submission is not None, "submission_not_configured")
        item = self.json(queue + "api/json")
        require(not item.get("cancelled"), "admission_canceled")
        executable = item.get("executable")
        if executable:
            url = executable["url"]
            expected = self.submission.removesuffix("buildWithParameters")
            require(re.fullmatch(re.escape(expected) + r"[1-9][0-9]*/", url), "unexpected_admission_run")
            return url
        return None

    def cancel(self, queue, run):
        require(self.submission is not None, "readonly_jenkins_client")
        if run:
            if self.json(run + "api/json").get("building"):
                self.request(run + "stop", b"", cancellation=True)
        else:
            number = queue.rstrip("/").rsplit("/", 1)[1]
            self.request(self.root + "/queue/cancelItem?id=" + number, b"", cancellation=True)

    def collect(self, url, sha, destination):
        child_url(self.root, url)
        relative = url[len(self.root):]
        require(re.fullmatch(r"(?:/job/[A-Za-z0-9_.%-]+)+/[1-9][0-9]*/", relative), "invalid_native_build_url")
        build = self.json(url + "api/json")
        values = [p.get("value") for a in build.get("actions", []) if a
                  for p in a.get("parameters", []) if p.get("name") == "SOURCE_SHA"]
        require(build.get("result") == "SUCCESS" and build.get("building") is False
                and values == [sha], "native_build_source_or_result_mismatch")
        require(any(a.get("relativePath") == "target/instabox.hpi" for a in build.get("artifacts", [])),
                "missing_hpi_artifact")
        package = self.request(url + "artifact/target/instabox.hpi", limit=64 * 1024 * 1024)[1]
        validate_hpi(package, sha)
        destination.mkdir(exist_ok=True)
        (destination / "instabox.hpi").write_bytes(package)
        (destination / "instabox.hpi.sha256").write_text(
            hashlib.sha256(package).hexdigest() + "  instabox.hpi\n", encoding="utf-8")


def github_json(repository, path):
    token = os.environ["GH_TOKEN"]
    request = urllib.request.Request(
        "https://api.github.com/repos/" + repository + "/" + path,
        headers={"Authorization": "Bearer " + token, "Accept": "application/vnd.github+json",
                 "X-GitHub-Api-Version": "2022-11-28"})
    with urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect()).open(request, timeout=30) as response:
        body = response.read(2 * 1024 * 1024 + 1)
        require(len(body) <= 2 * 1024 * 1024, "github_response_too_large")
        return json.loads(body)


def commit_status(repository, sha, context):
    statuses = [s for s in github_json(repository, "commits/" + sha + "/status?per_page=100")["statuses"]
                if s["context"] == context]
    require(len(statuses) <= 1, "ambiguous_jenkins_status")
    return statuses[0] if statuses else None


def main():
    sha = os.environ["GITHUB_SHA"]
    repository = os.environ["GITHUB_REPOSITORY"]
    require(os.environ["GITHUB_REF"] == "refs/heads/main", "main_branch_required")
    require(re.fullmatch(r"[a-f0-9]{40}", sha) and re.fullmatch(
        r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository), "invalid_source_identity")
    mode = os.environ.get("JENKINS_USE_SITE_ADMISSION", "false") or "false"
    require(mode in ("true", "false"), "invalid_site_admission_option")
    site_admission = mode == "true"
    automatic = os.environ.get("GITHUB_EVENT_NAME") == "status"
    require(automatic or os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch", "manual_or_status_event_required")
    context = os.environ.get("JENKINS_STATUS_CONTEXT", "")
    reporter = os.environ.get("JENKINS_REPORTER_ID", "")
    observer = site_admission or automatic
    require(not observer or context.strip(), "missing_status_context")
    require(not observer or re.fullmatch(r"[1-9][0-9]*", reporter), "missing_reporter_identity")
    if automatic:
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
        require(event.get("state") == "success" and event.get("context") == context
                and str(event.get("sender", {}).get("id")) == reporter
                and event.get("repository", {}).get("full_name") == repository
                and event["repository"].get("default_branch") == "main", "untrusted_package_status_event")
        sha = event.get("sha", "")
        require(isinstance(sha, str) and re.fullmatch(r"[a-f0-9]{40}", sha), "invalid_source_identity")
        require(github_json(repository, "branches/main").get("commit", {}).get("sha") == sha,
                "package_status_not_current_main")
    root = os.environ["JENKINS_URL"]
    jenkins = Jenkins(root, None, os.environ["JENKINS_AUTH"])
    if observer:
        deadline = time.monotonic() + 5400
        while time.monotonic() < deadline:
            status = commit_status(repository, sha, context)
            if status:
                require(str(status.get("creator", {}).get("id")) == reporter,
                        "unexpected_status_reporter")
                require(status.get("state") in ("pending", "success", "failure", "error"), "invalid_jenkins_status")
                require(status["state"] not in ("failure", "error"), "jenkins_check_failed")
                if status["state"] == "success":
                    jenkins.collect(status["target_url"], sha, Path("package"))
                    return
            time.sleep(15)
        raise PackageError("jenkins_package_status_timeout")
    # A submission is never retried: a lost response can still have queued work.
    producer = Jenkins(root, os.environ["JENKINS_JOB_URL"],
                       os.environ["JENKINS_TRIGGER_USER"] + ":" + os.environ["JENKINS_TRIGGER_TOKEN"])
    queue = producer.submit({"SOURCE_SHA": sha})
    completed = False
    run = None
    try:
        deadline = time.monotonic() + 5400
        while time.monotonic() < deadline:
            if run is None:
                run = producer.queued_run(queue)
            build = producer.json(run + "api/json") if run else None
            if build and not build.get("building") and build.get("result"):
                require(build["result"] == "SUCCESS", "jenkins_check_failed")
                jenkins.collect(run, sha, Path("package"))
                completed = True
                return
            time.sleep(15)
        raise PackageError("jenkins_admission_timeout")
    finally:
        if not completed:
            producer.cancel(queue, run)


def interrupted(signum, frame):
    raise InterruptedError("workflow_interrupted")


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, interrupted)
    signal.signal(signal.SIGINT, interrupted)
    try:
        main()
    except (PackageError, KeyError, ValueError, OSError, zipfile.BadZipFile) as error:
        # Never print service responses or credential-bearing transport exceptions.
        print(str(error) if isinstance(error, PackageError) else "package_failed_requires_reconciliation",
              file=sys.stderr)
        sys.exit(1)
