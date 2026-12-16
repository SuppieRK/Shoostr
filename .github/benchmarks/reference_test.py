"""Check socket trial isolation, workload matching and cleanup."""

from contextlib import redirect_stderr
import fcntl
from io import StringIO
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

from unittest.mock import patch

import reference
from reference import run_client


class ReferenceTest(unittest.TestCase):
    def test_timeout_stops_the_driver_and_releases_its_lock(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "trial.json"
            command = [sys.executable, "-c", """
import fcntl
import sys
import time
fcntl.flock(sys.stdout, fcntl.LOCK_EX)
print("started", flush=True)
time.sleep(30)
"""]
            with self.assertRaises(subprocess.TimeoutExpired):
                run_client(command, output, timeout=1)
            self.assertEqual("started", output.read_text().strip())

            # The driver holds this lock for its entire lifetime.
            with output.open() as trial:
                deadline = time.monotonic() + 2
                while True:
                    try:
                        fcntl.flock(trial, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        break
                    except BlockingIOError:
                        if time.monotonic() >= deadline:
                            self.fail("Timed-out driver still holds the output")
                        time.sleep(0.01)


class AcceptanceTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        self.before = root / "before"
        self.current = root / "candidate"
        for lib in (self.before, self.current):
            lib.mkdir()
            for jar in ("microbenchmarks-1.jar", "jetty-server-12.jar", "shoostr-core-1.jar"):
                (lib / jar).touch()
        library = patch.object(reference, "LIB", self.current / "*")
        library.start()
        self.addCleanup(library.stop)
        self.common = [str(root / "results"), "--server-cpus", "0", "--client-cpus", "2"]
        self.cli = self.common + ["--baseline-lib", str(self.before)]

    def test_quick_matrix_keeps_original_durations(self):
        args = reference.arguments(self.common)
        self.assertIsNone(args.accept)
        self.assertEqual((2, 5), (args.warmup, args.seconds))

    def test_invalid_acceptance_options_fail_before_launch(self):
        for extra in ([], ["--accept", "plain", "--warmup", "39"],
                      ["--accept", "plain", "--seconds", "59"],
                      ["--accept", "ws-native"],
                      ["--accept", "ws-managed", "--size", "64", "--load", "fixed"],
                      ["--accept", "receipt", "--size", "64"],
                      ["--accept", "plain", "--baseline-lib", str(self.current)],
                      ["--accept", "plain", "--baseline-lib", "absent"]):
            with self.subTest(extra=extra), redirect_stderr(StringIO()), self.assertRaises(SystemExit):
                reference.arguments(self.cli + extra)

    def test_inconsistent_jetty_distributions_fail_before_launch(self):
        (self.before / "jetty-server-12.jar").rename(self.before / "jetty-server-11.jar")
        with redirect_stderr(StringIO()), self.assertRaises(SystemExit):
            reference.arguments(self.cli + ["--accept", "plain"])

    @patch.object(reference, "http")
    @patch.object(reference, "serve")
    def test_each_http_block_matches_seed_and_load_on_three_fresh_servers(self, serve, http):
        args = reference.arguments(self.cli + ["--accept", "largeEcho"])
        corpus = self.before.parent / "corpus"
        corpus.mkdir()
        (corpus / "0.meta").write_text("expected")
        serve.return_value.__enter__.return_value = ("1234", str(corpus))
        reference.acceptance(args)
        self.assertEqual(15, serve.call_count)
        self.assertEqual(30, http.call_count)
        self.assertEqual((40, 60), (args.warmup, args.seconds))
        for index, call in enumerate(serve.call_args_list):
            trial, scenario = call.args
            block, position = divmod(index, 3)
            letter = ("ABC", "CBA", "BCA", "ACB", "CAB")[block][position]
            self.assertEqual(70625 + block, trial.seed)
            self.assertEqual((self.before if letter == "B" else self.current) / "*", trial.lib)
            self.assertEqual("largeEcho-jetty" if letter == "A" else "largeEcho-shoostr", scenario)
            for offset, phase in enumerate(("warm", "measure")):
                request = http.call_args_list[index * 2 + offset].args
                self.assertIs(trial, request[0])
                self.assertEqual(("largeEcho", "fixed", 4, phase), request[3:7])
        self.assertEqual(15, len(list(args.output.glob("*.timing"))))

    @patch.object(reference, "http")
    @patch.object(reference, "serve")
    def test_mismatched_corpus_stops_before_timing_the_second_server(self, serve, http):
        args = reference.arguments(self.cli + ["--accept", "plain"])
        (self.before / "0.out").write_bytes(b"different")
        serve.return_value.__enter__.side_effect = [("1", self.current), ("2", self.before)]
        with self.assertRaisesRegex(ValueError, "Different HTTP"):
            reference.acceptance(args)
        self.assertEqual(2, http.call_count)
        self.assertEqual(2, serve.return_value.__exit__.call_count)

    @patch.object(reference, "run_client")
    @patch.object(reference, "serve")
    def test_socket_warms_each_server_then_measures_with_the_current_client(self, serve, run):
        args = reference.arguments(self.cli + ["--accept", "ws-managed", "--size", "16384",
                                               "--load", "closed-1", "--warmup", "55"])
        serve.return_value.__enter__.return_value = ("1234", None)
        reference.acceptance(args)
        self.assertEqual(30, run.call_count)
        self.assertEqual(["ws-jetty", "ws-managed", "ws-managed"],
                         [call.args[1] for call in serve.call_args_list[:3]])
        for i, call in enumerate(run.call_args_list):
            command, path, timeout = call.args
            self.assertIn(str(self.current / "*"), command)
            self.assertNotIn(str(self.before / "*"), command)
            self.assertEqual(["16384", "1"], command[-4:-2])
            self.assertEqual("60" if i % 2 else "55", command[-1])
            self.assertTrue(path.name.endswith("-measure.json" if i % 2 else "-warm.json"))
            self.assertGreater(timeout, int(command[-1]))


if __name__ == "__main__":
    unittest.main()
