import json
import os
import tempfile
import unittest

import web_preview


def renders(root, states):
    """A renders directory holding `states`: (id, title, png bytes), in walk order."""
    os.makedirs(root, exist_ok=True)
    for state_id, _, data in states:
        with open(os.path.join(root, state_id + ".png"), "wb") as f:
            f.write(data)
    with open(os.path.join(root, "index.json"), "w", encoding="utf-8") as f:
        json.dump([{"id": s, "title": t} for s, t, _ in states], f)
    return root


class WebPreviewTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def dir(self, name, states):
        return web_preview.load(renders(os.path.join(self.tmp.name, name), states))

    def test_classifies_by_content_in_walk_order(self):
        before = self.dir("before", [("a", "A", b"1"), ("b", "B", b"2"), ("gone", "Gone", b"3")])
        after = self.dir("after", [("new", "New", b"9"), ("b", "B", b"changed"), ("a", "A", b"1")])
        self.assertEqual(
            web_preview.classify(after, before), (["b"], ["new"], ["gone"], ["a"])
        )

    def test_comment_shows_changes_before_and_after(self):
        before = self.dir("before", [("a", "A", b"1"), ("b", "B", b"2")])
        after = self.dir("after", [("a", "A", b"1"), ("b", "B", b"changed")])
        body = web_preview.comment(after, before, "https://x/after/", "https://x/before", "0123456789")
        self.assertTrue(body.startswith(web_preview.MARKER))
        self.assertIn("1 changed.", body)
        self.assertIn("1 of 2 states unchanged", body)
        self.assertIn("`0123456`", body)
        self.assertIn('<img src="https://x/before/b.png"', body)
        self.assertIn('<img src="https://x/after/b.png"', body)
        self.assertNotIn("https://x/before/a.png", body, "an unchanged state is not shown twice")
        self.assertIn("<details><summary>All 2 states</summary>", body)

    def test_comment_without_a_baseline_opens_the_gallery(self):
        after = self.dir("after", [("a", "A \"quoted\"", b"1")])
        body = web_preview.comment(after, [], "https://x/after", "", "abc")
        self.assertIn("No baseline from `main` yet", body)
        self.assertIn("<details open>", body)
        self.assertIn('alt="A &quot;quoted&quot;"', body)
        self.assertNotIn("### New", body)

    def test_comment_says_when_nothing_changed(self):
        states = [("a", "A", b"1")]
        body = web_preview.comment(self.dir("after", states), self.dir("before", states), "u", "v", "abc")
        self.assertIn("No visual changes to the pages or windows.", body)
        self.assertNotIn("### Changed", body)

    def test_merge_keeps_each_source_in_order(self):
        web = renders(os.path.join(self.tmp.name, "web"), [("b", "B", b"1"), ("a", "A", b"2")])
        desk = renders(os.path.join(self.tmp.name, "desk"), [("d", "D", b"3")])
        out = os.path.join(self.tmp.name, "out")
        web_preview.merge(out, [web, desk])
        self.assertEqual([s[0] for s in web_preview.load(out)], ["b", "a", "d"])
        with self.assertRaises(ValueError):
            web_preview.merge(os.path.join(self.tmp.name, "again"), [web, web])

    def test_missing_renders_load_as_nothing(self):
        self.assertEqual(web_preview.load(""), [])
        self.assertEqual(web_preview.load(os.path.join(self.tmp.name, "absent")), [])


if __name__ == "__main__":
    unittest.main()
