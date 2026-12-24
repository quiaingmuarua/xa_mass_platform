import hashlib
import json
import os
import unittest
from unittest.mock import MagicMock, patch

import run_retention_proof as proof


class HistoryEvidenceTest(unittest.TestCase):
    def test_export_consumes_the_stream_then_closes_the_observer(self):
        pg = MagicMock(prefix=[], port=6543, name="test_proof")
        with patch.object(proof.subprocess,"Popen") as start:
            child = start.return_value.__enter__.return_value
            child.wait.return_value = 0
            child.stdout = iter([json.dumps(["one",json.dumps({"code":"200","opaqueResultPayload":"原始结果"})]),
                                 json.dumps(["two",json.dumps({"code":"500"})])])
            count, digest = proof.archived_successes(pg, "history-" + "a"*64)
            self.assertEqual(1,count)
            expected = json.dumps({"messageId":"one","opaqueResultPayload":"原始结果"},
                                  ensure_ascii=False,separators=(",",":")) + os.linesep
            self.assertEqual(hashlib.sha256(expected.encode()).hexdigest(),digest)
            child.wait.assert_called_once()
            start.return_value.__exit__.assert_called_once()
