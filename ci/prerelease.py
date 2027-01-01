"""Publish an already accepted Jenkins archive from the protected manual job."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

from hpi import package, require


def gh(*arguments):
    return subprocess.run(["gh", *arguments], capture_output=True, text=True, timeout=90, check=False)


def lookup(path, *, optional=False):
    result = gh("api", "--hostname", "github.com", path)
    if optional and result.returncode and "(HTTP 404)" in result.stderr:
        return None
    require(result.returncode == 0, "release_metadata_unavailable")
    body = json.loads(result.stdout)
    require(isinstance(body, dict), "invalid_release_metadata")
    return body


def matches(repo, tag, sha, files, *, prerelease):
    release = lookup(f"repos/{repo}/releases/tags/{tag}", optional=True)
    ref = lookup(f"repos/{repo}/git/ref/tags/{tag}", optional=True)
    if release is None:
        require(ref is None, "unresolved_release_tag")
        return False
    require(ref and ref["object"]["type"] == "commit" and ref["object"]["sha"] == sha
            and release["tag_name"] == tag and release["prerelease"] is prerelease
            and release["draft"] is False, "conflicting_release")
    assets = release["assets"]
    require(len(assets) == len(files) and {item["name"] for item in assets} == set(files),
            "unexpected_release_assets")
    for item in assets:
        data = files[item["name"]]
        require(item["state"] == "uploaded" and item["size"] == len(data)
                and item["digest"] == "sha256:" + hashlib.sha256(data).hexdigest(), "release_asset_mismatch")
    return True


def create_release(directory, repo, tag, sha, files, *, prerelease, latest, title, notes):
    if matches(repo, tag, sha, files, prerelease=prerelease):
        return
    # Never overwrite a tag or retry a create after a lost response. Reconcile by identity and digest.
    try:
        gh("release", "create", tag, *(str(directory / name) for name in files),
           "--repo", "github.com/" + repo, "--target", sha, *(["--prerelease"] if prerelease else []),
           "--latest" if latest else "--latest=false", "--title", title, "--notes", notes)
    except subprocess.TimeoutExpired:
        pass
    require(matches(repo, tag, sha, files, prerelease=prerelease), "unconfirmed_release")


def publish(directory, sha, origin):
    files = package(directory, sha)
    remote = re.fullmatch(r"(?:https://github\.com/|git@github\.com:)([A-Za-z0-9-]+/instabox-jenkins-plugin)(?:\.git)?",
                          origin)
    require(remote, "unexpected_release_repository")
    repo = remote.group(1)
    require(lookup(f"repos/{repo}/commits/main")["sha"] == sha, "stale_main_revision")
    create_release(directory, repo, "build-" + sha, sha, files, prerelease=True, latest=False,
                   title="InstaBox build " + sha, notes="Jenkins-verified development package for " + sha)


if __name__ == "__main__":
    require(os.environ.get("PUBLISH") == "true" and os.environ.get("GH_TOKEN"), "publication_not_authorized")
    number = os.environ["VERIFY_BUILD"]
    require(re.fullmatch(r"[1-9][0-9]*", number), "invalid_verify_build")
    publish(Path("accepted", number, "target"), os.environ["SOURCE_SHA"], os.environ["GIT_URL"])
