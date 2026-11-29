package ee.schimke.composeai.cli.simulator.browser

import kotlinx.serialization.json.JsonPrimitive

/**
 * The `browser` command's selectors, resolved in the page by [FIND], a JavaScript function of the
 * selector that returns the element or null. Every step searches open shadow roots as well as the
 * document, so a web component's inner `input` is found by `input[name=username]`:
 * - a CSS selector: the first matching element that is rendered (has a layout box), else the first;
 * - `text=Log in`: the innermost element whose text contains it, ignoring case;
 * - `a >>> b`: `b` searched inside each match of `a` (its shadow root and its children), as
 *   Playwright's piercing combinator.
 */
internal object BrowserSelectors {

  const val FIND =
    """
(selector) => {
  const roots = (root) => {
    const out = [root];
    const walk = (node) => {
      for (const el of node.querySelectorAll('*')) {
        if (el.shadowRoot) { out.push(el.shadowRoot); walk(el.shadowRoot); }
      }
    };
    walk(root);
    return out;
  };
  const rendered = (el) => el.getClientRects().length > 0;
  const byCss = (scope, css) => {
    const found = [];
    for (const root of roots(scope)) for (const el of root.querySelectorAll(css)) found.push(el);
    return found;
  };
  const byText = (scope, text) => {
    const needle = text.trim().toLowerCase();
    const found = [];
    for (const root of roots(scope)) {
      for (const el of root.querySelectorAll('*')) {
        if (['SCRIPT', 'STYLE', 'TEMPLATE'].includes(el.tagName)) continue;
        const own = (el.innerText !== undefined ? el.innerText : el.textContent) || '';
        if (own.toLowerCase().includes(needle)) found.push(el);
      }
    }
    // The innermost: no other match inside it.
    return found.filter((el) => !found.some((o) => o !== el && el.contains(o)));
  };
  let scopes = [document];
  for (const raw of selector.split('>>>')) {
    const part = raw.trim();
    const next = [];
    for (const scope of scopes) {
      const bases = scope === document ? [document] : [scope.shadowRoot, scope].filter(Boolean);
      for (const base of bases) {
        next.push(...(part.startsWith('text=') ? byText(base, part.slice(5)) : byCss(base, part)));
      }
    }
    if (next.length === 0) return null;
    scopes = [...new Set(next)];
  }
  return scopes.find(rendered) || scopes[0];
}
"""

  /** An expression that calls [body] with `el`, the element [selector] finds (or null). */
  fun withElement(selector: String, body: String): String =
    "(() => { const el = ($FIND)(${JsonPrimitive(selector)}); $body })()"
}
