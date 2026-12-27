import importlib.util
import io
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("source_revision", Path(__file__).with_name("source-revision.py"))
source = importlib.util.module_from_spec(spec)
spec.loader.exec_module(source)


class SourceRevisionTests(unittest.TestCase):
    def test_git_archive_embeds_its_actual_commit_without_git_directory(self):
        # A bare synthetic fixture exercises the same git-archive producer as CI.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            repository = root / "fixture.git"
            subprocess.check_call(["git", "init", "--bare", "--quiet", str(repository)])
            def git(*args, data=None):
                return subprocess.check_output(["git", "--git-dir=" + str(repository), *args], input=data)
            attributes = git("hash-object", "-w", "--stdin", data=b".git_archival.txt export-subst\n").strip()
            marker = git("hash-object", "-w", "--stdin", data=b"$Format:%H$\n").strip()
            tree = git("mktree", data=b"100644 blob " + attributes + b"\t.gitattributes\n"
                       + b"100644 blob " + marker + b"\t.git_archival.txt\n").strip().decode()
            sha = git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                      "commit-tree", tree, data=b"Synthetic archive fixture\n").strip().decode()
            archive_root = root / "archive"
            archive_root.mkdir()
            with tarfile.open(fileobj=io.BytesIO(git("archive", sha))) as archive:
                marker_text = archive.extractfile(".git_archival.txt").read().decode()
            (archive_root / ".git_archival.txt").write_text(marker_text)
            self.assertFalse((archive_root / ".git").exists())
            self.assertEqual(sha, source.revision(archive_root, sha))

    def test_archive_requires_full_matching_revision(self):
        sha = "1" * 40
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for value in ("$Format:%H$", sha[:12], "", sha + "\n" + sha):
                (root / ".git_archival.txt").write_text(value)
                with self.subTest(value=value), self.assertRaises(ValueError):
                    source.revision(root, sha)
            (root / ".git_archival.txt").write_text(sha + "\n")
            self.assertEqual(sha, source.revision(root, sha))
            with self.assertRaises(ValueError):
                source.revision(root, "2" * 40)

    def test_git_checkout_uses_git_and_rejects_requested_mismatch(self):
        sha = "1" * 40
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / ".git").mkdir()
            with patch.object(source.subprocess, "check_output", side_effect=[sha + "\n", b""]) as git:
                self.assertEqual(sha, source.revision(root, sha))
                git.assert_any_call(["git", "rev-parse", "HEAD"], cwd=root, text=True)
                git.assert_any_call(["git", "status", "--porcelain"], cwd=root)
            with patch.object(source.subprocess, "check_output", return_value=sha + "\n"):
                with self.assertRaises(ValueError):
                    source.revision(root, "2" * 40)
            with patch.object(source.subprocess, "check_output", side_effect=[sha + "\n", b" M pom.xml\n"]):
                with self.assertRaisesRegex(ValueError, "source_checkout_dirty"):
                    source.revision(root, sha)
