#!/usr/bin/env python3
"""Tests for how maven-publish-plan.sh finds a module's published version when Maven Central refuses."""
import io
import pathlib
import re
import sys
import types
import unittest
import urllib.error
import urllib.request
from contextlib import redirect_stderr

here = pathlib.Path(__file__).resolve().parent
script = next(p for p in (here / "maven-publish-plan.sh", here.parent / "maven-publish-plan.sh") if p.is_file())
# The plan is one program inside the shell script; this is the part of it under test.
source = re.search(r"^def ask\(.*?(?=^if manifest_path:)", script.read_text(), re.S | re.M).group(0)


class CentralReleaseTest(unittest.TestCase):
    def find(self, central):
        """`central` is its answers in turn, the last repeating; an int is an HTTP status."""
        self.asked, self.waited = [], []
        answers = {"central": list(central)}

        def urlopen(url, timeout):
            name = url.split("/")[0]
            self.asked.append(name)
            answer = answers[name].pop(0) if len(answers[name]) > 1 else answers[name][0]
            if isinstance(answer, int):
                raise urllib.error.HTTPError(url, answer, "refused", {}, None)
            return io.BytesIO(answer.encode() if "<" in answer else f"<release>{answer}</release>".encode())

        scope = {
            "CENTRAL": "central", "GROUP_PATH": "g", "re": re, "sys": sys,
            "urllib": types.SimpleNamespace(request=types.SimpleNamespace(urlopen=urlopen), error=urllib.error),
            "time": types.SimpleNamespace(sleep=self.waited.append),
        }
        exec(source, scope)
        self.log = io.StringIO()
        with redirect_stderr(self.log):
            return scope["central_release"]("lib")

    def test_central_answers(self):
        self.assertEqual(self.find(["1.2.0"]), "1.2.0")
        self.assertEqual(self.asked, ["central"])

    def test_central_is_asked_again_before_giving_up(self):
        for status in (429, 404, 503):
            with self.subTest(status):
                self.assertEqual(self.find([status, status, "1.2.0"]), "1.2.0")
                self.assertEqual(self.waited, [5, 15])

    def test_a_module_still_in_doubt_publishes(self):
        for answer in (429, 404, "<html>busy</html>"):
            with self.subTest(answer):
                self.assertIsNone(self.find([answer]))
                self.assertIn("publishing", self.log.getvalue())
                self.assertEqual(self.waited, [5, 15, 30])


if __name__ == "__main__":
    unittest.main()
