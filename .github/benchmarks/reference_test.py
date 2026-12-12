"""Check cleanup of the client that runs under GNU time."""

import fcntl
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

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


if __name__ == "__main__":
    unittest.main()
