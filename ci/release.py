"""Publish the verified plugin from an InstaBox CI run on main."""
import os
from pathlib import Path
import re

from hpi import package, require
from prerelease import create_release, lookup


def version_number(tag):
    require(re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag), "unexpected_release_tag")
    return tuple(map(int, tag[1:].split(".")))


def publish(directory, repo, sha, version):
    tag = "v" + version
    number = version_number(tag)
    files = package(directory, sha, version=version)
    # Release jobs run one at a time, but builds can finish out of order.
    current = lookup(f"repos/{repo}/releases/latest", optional=True)
    latest = current is None or number > version_number(current["tag_name"])
    create_release(directory, repo, tag, sha, files, prerelease=False, latest=latest,
                   title="InstaBox for Jenkins " + version,
                   notes="Download instabox.hpi and verify it with instabox.hpi.sha256.\n\nCommit " + sha)


if __name__ == "__main__":
    require(os.environ["GITHUB_EVENT_NAME"] == "push" and os.environ["GITHUB_REF"] == "refs/heads/main"
            and os.environ.get("GH_TOKEN"), "publication_not_authorized")
    publish(Path("target"), os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_SHA"], os.environ["PLUGIN_VERSION"])
