import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[5]))
from distribution.preview_candidate import PREVIEW, unpack_candidate


class PreviewCandidateTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.archive = self.root / f"{PREVIEW}.zip"
        self.commit = "c" * 40
        with zipfile.ZipFile(self.archive, "w") as bundle:
            bundle.writestr(f"{PREVIEW}/preview-manifest.json", json.dumps({"gitCommit": self.commit}))
        sha256 = hashlib.sha256(self.archive.read_bytes()).hexdigest()
        self.coordinates = dict(commit=self.commit, sha256=sha256, producer_attempt=1,
                                artifact_name="xa-mass-scenario-preview-1")
        self.destination = self.root / "unpacked"
        self.receipt = self.root / "consumer.json"
        self.write_verification(self.commit, sha256)

    def write_verification(self, commit, sha256):
        (self.root / "archive-verification.json").write_text(json.dumps({
            "passed": True, "gitCommit": commit, "archiveSha256": sha256,
            "scenarios": ["sms", "messages", "batch-checks", "chat"],
        }), encoding="utf-8")

    def consume(self, **changes):
        unpack_candidate(self.root, self.destination, self.receipt, **(self.coordinates | changes))

    def test_rerun_consumes_the_successful_producer_attempt(self):
        with patch.dict("os.environ", GITHUB_RUN_ATTEMPT="2"):
            self.consume()
        evidence = json.loads(self.receipt.read_text(encoding="utf-8"))
        self.assertEqual(evidence["producerAttempt"], 1)
        self.assertEqual(evidence["archiveSha256"], self.coordinates["sha256"])
        self.assertEqual(evidence["gitCommit"], self.commit)
        self.assertEqual(evidence["artifactName"], "xa-mass-scenario-preview-1")
        self.assertTrue((self.destination / PREVIEW / "preview-manifest.json").is_file())

    def test_mismatched_attempt_or_hash_cannot_extract(self):
        with self.assertRaisesRegex(ValueError, "producer attempt"):
            self.consume(producer_attempt=2)
        with self.archive.open("ab") as stream:
            stream.write(b"changed")
        with self.assertRaisesRegex(ValueError, "SHA256"):
            self.consume()
        self.assertFalse(self.destination.exists())
        self.assertFalse(self.receipt.exists())

    def test_missing_archive_does_not_fall_back_to_a_workspace_zip(self):
        self.archive.unlink()
        with self.assertRaises(FileNotFoundError):
            self.consume()
        self.assertFalse(self.receipt.exists())

    def test_both_receipt_and_zip_must_match_the_checkout(self):
        other = "a" * 40
        with self.assertRaisesRegex(ValueError, "receipt"):
            self.consume(commit=other)
        self.write_verification(other, self.coordinates["sha256"])
        with self.assertRaisesRegex(ValueError, "manifest"):
            self.consume(commit=other)
        self.assertFalse(self.destination.exists())


if __name__ == "__main__":
    unittest.main()
