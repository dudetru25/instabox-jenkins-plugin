"""Validate the exact Jenkins artifact pair before archiving or publishing."""
import argparse
import hashlib
import io
from pathlib import Path
import re
import xml.etree.ElementTree as ET
import zipfile


class PackageError(ValueError):
    pass


def require(condition, reason):
    if not condition:
        raise PackageError(reason)


def regular(path, limit):
    require(not path.is_symlink() and path.is_file() and 0 < path.stat().st_size <= limit,
            "missing_or_invalid_" + path.name)
    return path.read_bytes()


def validate_hpi(data, sha, *, version=None):
    require(re.fullmatch(r"[0-9a-f]{40}", sha), "invalid_source_revision")
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        files = archive.infolist()
        require(len(set(archive.namelist())) == len(files)
                and sum(entry.file_size for entry in files) <= 128 * 1024 * 1024,
                "invalid_hpi_contents")
        manifest_path = "META-INF/MANIFEST.MF"
        require(manifest_path in archive.namelist()
                and archive.getinfo(manifest_path).file_size <= 2 * 1024 * 1024
                and "WEB-INF/lib/instabox.jar" in archive.namelist()
                and archive.getinfo("WEB-INF/lib/instabox.jar").file_size > 0
                and archive.testzip() is None, "invalid_hpi")
        manifest = archive.read(manifest_path).decode()
        main = manifest.replace("\r\n", "\n").replace("\r", "\n").split("\n\n", 1)[0].replace("\n ", "")
        flags = re.MULTILINE | re.IGNORECASE
        require(re.findall(r"^Short-Name: (.*)$", main, flags) == ["instabox"], "unexpected_hpi")
        urls = re.findall(r"^Url: (.+)$", main, flags)
        require(len(urls) == 1 and re.findall(r"^Plugin-ScmUrl: (.+)$", main, flags) == urls, "hpi_scm_mismatch")
        versions = re.findall(r"^Plugin-Version: (.+)$", main, flags)
        require(len(versions) == 1 and "private-" not in versions[0].lower(), "private_hpi_version")
        if version is not None:
            require(versions[0] == f"{version} ({sha})", "hpi_version_mismatch")
        require(re.findall(r"^Implementation-Build: (.*)$", main, flags) == [sha], "hpi_source_mismatch")


def check_reports(directory):
    require(not directory.is_symlink(), "invalid_report_directory")
    passed = 0
    for path in directory.glob("TEST-*.xml"):
        suite = ET.fromstring(regular(path, 32 * 1024 * 1024))
        require(suite.tag == "testsuite" and suite.get("errors") == "0" and suite.get("failures") == "0"
                and suite.find(".//failure") is None and suite.find(".//error") is None,
                "unsuccessful_test_report")
        passed += sum(case.find("skipped") is None for case in suite.findall("testcase"))
    require(passed, "missing_test_results")


def package(directory, sha, *, create=False, version=None):
    require(not directory.is_symlink() and directory.is_dir(), "invalid_package_directory")
    hpi = directory / "instabox.hpi"
    checksum = directory / "instabox.hpi.sha256"
    data = regular(hpi, 64 * 1024 * 1024)
    validate_hpi(data, sha, version=version)
    expected = (hashlib.sha256(data).hexdigest() + "  instabox.hpi\n").encode("ascii")
    if create:
        check_reports(directory / "surefire-reports")
        with checksum.open("xb") as output:
            output.write(expected)
    require(regular(checksum, 128) == expected, "hpi_checksum_mismatch")
    return {hpi.name: data, checksum.name: expected}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("sha")
    parser.add_argument("--create", action="store_true", help="Create the checksum after Maven verification")
    args = parser.parse_args()
    package(args.directory, args.sha, create=args.create)
