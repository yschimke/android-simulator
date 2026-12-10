import json
import os
import tempfile
import unittest

import web_preview

try:
    import PIL  # noqa: F401

    HAVE_PIL = True
except ImportError:
    HAVE_PIL = False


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
        self.assertEqual([os.path.basename(s[3]) for s in web_preview.load(out)], ["d.png", "m.gif"])

    @unittest.skipUnless(HAVE_PIL, "needs Pillow")
    def test_rendering_noise_is_unchanged_and_a_real_change_is_not(self):
        from PIL import Image

        def png(path, pixels):
            image = Image.new("RGB", (100, 100), (200, 200, 200))
            for xy, rgb in pixels:
                image.putpixel(xy, rgb)
            image.save(path)
            return path

        base = png(os.path.join(self.tmp.name, "base.png"), [])
        # A few levels off over a whole region: one runner's llvmpipe against another's.
        noisy = Image.open(base).point(lambda v: v + 6)
        noisy.save(os.path.join(self.tmp.name, "noisy.png"))
        self.assertTrue(web_preview.same_picture(base, os.path.join(self.tmp.name, "noisy.png")))
        # One pixel far off is a real change, however small.
        dot = png(os.path.join(self.tmp.name, "dot.png"), [((50, 50), (0, 0, 0))])
        self.assertFalse(web_preview.same_picture(base, dot))
        # A broad change of a little more than noise is a real change too.
        shifted = Image.open(base).point(lambda v: v + 20)
        shifted.save(os.path.join(self.tmp.name, "shifted.png"))
        self.assertFalse(web_preview.same_picture(base, os.path.join(self.tmp.name, "shifted.png")))

        before = [("s", "S", "1", base)]
        after = [("s", "S", "2", os.path.join(self.tmp.name, "noisy.png"))]
        self.assertEqual(web_preview.classify(after, before), ([], [], [], ["s"]))

    @unittest.skipUnless(HAVE_PIL, "needs Pillow")
    def test_a_sliver_on_an_edge_is_noise_and_more_of_them_is_not(self):
        from PIL import Image

        def striped(path, pixels=()):
            # A light body beside a dark one, the edge at x = 50, as a 3D view's silhouette is.
            image = Image.new("RGB", (100, 100), (230, 230, 230))
            image.paste((40, 40, 40), (50, 0, 100, 100))
            for xy, rgb in pixels:
                image.putpixel(xy, rgb)
            image.save(path)
            return path

        base = striped(os.path.join(self.tmp.name, "edge.png"))
        # Two pixels on the edge, one runner's llvmpipe covering a sliver the other's misses.
        sliver = striped(
            os.path.join(self.tmp.name, "sliver.png"), [((49, 30), (40, 40, 40)), ((50, 31), (230, 230, 230))]
        )
        self.assertTrue(web_preview.same_picture(base, sliver))
        self.assertTrue(web_preview.same_picture(sliver, base))
        # The same, but far from the edge: on a flat fill, a real change.
        dot = striped(os.path.join(self.tmp.name, "dot.png"), [((20, 30), (40, 40, 40))])
        self.assertFalse(web_preview.same_picture(base, dot))
        # An edge moved along more than a few pixels is a real change too.
        moved = striped(
            os.path.join(self.tmp.name, "moved.png"),
            [((49, y), (40, 40, 40)) for y in range(web_preview.NOISE_EDGE_PIXELS + 1)],
        )
        self.assertFalse(web_preview.same_picture(base, moved))

    @unittest.skipUnless(HAVE_PIL, "needs Pillow")
    def test_a_gif_is_compared_frame_by_frame(self):
        from PIL import Image

        def gif(path, frames):
            images = [Image.new("RGB", (40, 40), c) for c in frames]
            images[0].save(path, save_all=True, append_images=images[1:], duration=80, loop=0)
            return path

        a = gif(os.path.join(self.tmp.name, "a.gif"), [(10, 10, 10), (200, 0, 0)])
        b = gif(os.path.join(self.tmp.name, "b.gif"), [(14, 10, 10), (204, 0, 0)])
        c = gif(os.path.join(self.tmp.name, "c.gif"), [(10, 10, 10), (0, 0, 200)])
        d = gif(os.path.join(self.tmp.name, "d.gif"), [(10, 10, 10)])
        self.assertTrue(web_preview.same_picture(a, b))
        self.assertFalse(web_preview.same_picture(a, c), "a frame changed")
        self.assertFalse(web_preview.same_picture(a, d), "a frame went")

    @unittest.skipUnless(HAVE_PIL, "needs Pillow")
    def test_a_gif_at_another_pace_is_a_real_change(self):
        from PIL import Image

        def gif(path, duration, loop=0):
            images = [Image.new("RGB", (40, 40), c) for c in [(10, 10, 10), (200, 0, 0)]]
            images[0].save(path, save_all=True, append_images=images[1:], duration=duration, loop=loop)
            return path

        a = gif(os.path.join(self.tmp.name, "a.gif"), 80)
        self.assertTrue(web_preview.same_picture(a, gif(os.path.join(self.tmp.name, "b.gif"), 80)))
        self.assertFalse(web_preview.same_picture(a, gif(os.path.join(self.tmp.name, "c.gif"), 60)), "faster")
        self.assertFalse(web_preview.same_picture(a, gif(os.path.join(self.tmp.name, "d.gif"), 80, 1)), "loops once")

    def test_missing_renders_load_as_nothing(self):
        self.assertEqual(web_preview.load(""), [])
        self.assertEqual(web_preview.load(os.path.join(self.tmp.name, "absent")), [])


if __name__ == "__main__":
    unittest.main()
