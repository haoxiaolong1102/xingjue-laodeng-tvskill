import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class BridgeApiProtocol(unittest.TestCase):
    @unittest.skipUnless(os.environ.get("TV_BRIDGE_JSON_JAR"), "set TV_BRIDGE_JSON_JAR for the offline JVM API checks")
    def test_real_api_server_against_offline_upstream_fixtures(self):
        root = Path(__file__).resolve().parents[1]
        dependency = Path(os.environ["TV_BRIDGE_JSON_JAR"]).resolve()
        self.assertTrue(dependency.is_file(), "Missing org.json test dependency")
        java_home = os.environ.get("TV_BRIDGE_JAVA_HOME")
        def executable(name):
            return str(Path(java_home) / "bin" / name) if java_home else shutil.which(name)
        with tempfile.TemporaryDirectory() as directory:
            result = subprocess.run([executable("javac"), "-encoding", "UTF-8", "-cp", str(dependency), "-d", directory,
                                     str(root / "tools/libretv-bridge/src/com/xingjue/bridge/ApiServer.java"),
                                     str(root / "tests/BridgeApiChecks.java")], capture_output=True, text=True, timeout=30)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            result = subprocess.run([executable("java"), "-cp", directory + os.pathsep + str(dependency), "BridgeApiChecks"],
                                    capture_output=True, text=True, timeout=45)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("offline API assertions", result.stdout)


if __name__ == "__main__":
    unittest.main()
