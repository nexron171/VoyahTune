import hashlib
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from prepare_native_dependencies import patch_bytes


class NativePatchBytesTest(unittest.TestCase):
    def test_git_windows_line_endings_preserve_the_locked_patch(self):
        content = b"--- a/example\n+++ b/example\n@@ -1 +1 @@\n-old\n+new\n"
        digest = hashlib.sha256(content).hexdigest()
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "input.patch"
            path.write_bytes(content.replace(b"\n", b"\r\n"))
            self.assertEqual(patch_bytes(path, digest), content)
            path.write_bytes(content.replace(b"+new", b"+different"))
            with self.assertRaises(RuntimeError):
                patch_bytes(path, digest)


if __name__ == "__main__":
    unittest.main()
