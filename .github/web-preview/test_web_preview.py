import json
import os
import tempfile
import unittest

import web_preview


def renders(root, states, extension=".png"):
    """A renders directory holding `states`: (id, title, picture bytes), in walk order."""
    os.makedirs(root, exist_ok=True)
    for state_id, _, data in states:
        with open(os.path.join(root, state_id + extension), "wb") as f:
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

    def test_comment_shows_only_changes_before_and_after(self):
        before = self.dir("before", [("a", "A", b"1"), ("b", "B", b"2"), ("gone", "Gone", b"3")])
        after = self.dir("after", [("a", "A", b"1"), ("b", "B", b"changed"), ("n", "N", b"4")])
        body = web_preview.comment(after, before, "https://x/after/", "https://x/before", "0123456789")
        self.assertTrue(body.startswith(web_preview.MARKER))
        self.assertIn("`0123456`", body)
        self.assertIn('<img src="https://x/before/b.png"', body)
        self.assertIn('<img src="https://x/after/b.png"', body)
        self.assertIn('<img src="https://x/after/n.png"', body)
        self.assertIn("**Gone** (`gone`)", body)
        self.assertNotIn("a.png", body, "an unchanged state is not shown")
        self.assertIn("_1 state(s) unchanged._", body)

    def test_comment_without_a_baseline_names_the_states(self):
        after = self.dir("after", [("a", "A", b"1"), ("b", "B", b"2")])
        body = web_preview.comment(after, [], "https://x/after", "", "abc")
        self.assertIn("No baseline from `main` yet", body)
        self.assertIn("- **A** (`a`)", body)
        self.assertNotIn("<img", body)

    def test_comment_says_when_nothing_changed(self):
        states = [("a", "A", b"1")]
        body = web_preview.comment(self.dir("after", states), self.dir("before", states), "u", "v", "abc")
        self.assertIn("No visual changes detected.", body)
        self.assertIn("_1 state(s) unchanged._", body)
        self.assertNotIn("<img", body)

    def test_merge_keeps_each_source_in_order(self):
        web = renders(os.path.join(self.tmp.name, "web"), [("b", "B", b"1"), ("a", "A", b"2")])
        desk = renders(os.path.join(self.tmp.name, "desk"), [("d", "D", b"3")])
        out = os.path.join(self.tmp.name, "out")
        web_preview.merge(out, [web, desk])
        self.assertEqual([s[0] for s in web_preview.load(out)], ["b", "a", "d"])
        with self.assertRaises(ValueError):
            web_preview.merge(os.path.join(self.tmp.name, "again"), [web, web])

    def test_an_animated_state_is_shown_as_its_gif(self):
        before = web_preview.load(renders(os.path.join(self.tmp.name, "before"), [("t", "T", b"1")], ".gif"))
        after = web_preview.load(renders(os.path.join(self.tmp.name, "after"), [("t", "T", b"2")], ".gif"))
        body = web_preview.comment(after, before, "https://x/after", "https://x/before", "abc")
        self.assertIn('<img src="https://x/before/t.gif"', body)
        self.assertIn('<img src="https://x/after/t.gif"', body)

    def test_merge_copies_gifs_beside_pngs(self):
        desk = renders(os.path.join(self.tmp.name, "desk"), [("d", "D", b"3")])
        moving = renders(os.path.join(self.tmp.name, "moving"), [("m", "M", b"4")], ".gif")
        out = os.path.join(self.tmp.name, "out")
        web_preview.merge(out, [desk, moving])
        self.assertEqual([s[3] for s in web_preview.load(out)], ["d.png", "m.gif"])

    def test_missing_renders_load_as_nothing(self):
        self.assertEqual(web_preview.load(""), [])
        self.assertEqual(web_preview.load(os.path.join(self.tmp.name, "absent")), [])


if __name__ == "__main__":
    unittest.main()
