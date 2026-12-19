import pathlib
import subprocess
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent / "install.sh"


class InstallShVersionValidationTest(unittest.TestCase):
    def run_install(self, version: str) -> subprocess.CompletedProcess:
        return subprocess.run(
            ["bash", str(SCRIPT), version],
            capture_output=True,
            text=True,
            check=False,
        )

    def test_rejects_traversal_and_shell_metacharacters(self):
        bad_versions = [
            "0.7.0-../../etc",
            "0.7.0/../../etc",
            "0.7.0-foo/bar",
            "0.7.0;id",
            "0.7.0$(id)",
            "0.7.0`id`",
            "0.7.0-a..b",
            "../0.7.0",
        ]
        for version in bad_versions:
            with self.subTest(version=version):
                result = self.run_install(version)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("not a release version", result.stderr)


if __name__ == "__main__":
    unittest.main()
