// The index's quick filters (#sim-filters): a text search and chips for each app framework and
// form factor. Chips within a group are alternatives (any of them); the search and the groups
// must all match. An app tile or item matches by its data-search, data-frameworks and
// data-devices; a repository with nothing left to show is hidden, the favourites row included.
// The filters are kept in the URL (?q=, ?framework=, ?device=, each comma-separated) so a
// filtered view can be shared or reloaded. favourites.js fires `sim-rendered` after it redraws.
(() => {
  const form = document.getElementById('sim-filters');
  const root = document.getElementById('sim-repos');
  const none = document.getElementById('sim-filter-none');
  if (!form || !root) return;
  const input = form.querySelector('input[name="q"]');
  const count = form.querySelector('.count');
  const groups = Array.from(form.querySelectorAll('.chips[data-filter]'));
  const chosen = {};
  const params = new URLSearchParams(location.search);
  input.value = params.get('q') || '';
  groups.forEach((g) => {
    const key = g.dataset.filter;
    const chips = Array.from(g.querySelectorAll('button.chip'));
    // Only values with a chip on this page: one from an old or edited link that has none could
    // never be cleared, and would hide every app.
    const offered = new Set(chips.map((b) => b.dataset.value));
    const values = (params.get(key) || '').split(',').filter((v) => offered.has(v));
    chosen[key] = new Set(values);
    chips.forEach((b) => {
      b.setAttribute('aria-pressed', chosen[key].has(b.dataset.value) ? 'true' : 'false');
    });
  });
  const attribute = { framework: 'frameworks', device: 'devices' };
  function matches(li, words) {
    const text = li.dataset.search || '';
    if (!words.every((w) => text.includes(w))) return false;
    return groups.every((g) => {
      const want = chosen[g.dataset.filter];
      if (!want.size) return true;
      const have = (li.dataset[attribute[g.dataset.filter]] || '').split(' ');
      return have.some((v) => want.has(v));
    });
  }
  function apply() {
    const words = input.value.toLowerCase().split(/\s+/).filter(Boolean);
    const active = words.length > 0 || groups.some((g) => chosen[g.dataset.filter].size > 0);
    const shown = new Set();
    root.querySelectorAll('section.repo').forEach((s) => {
      let any = false;
      s.querySelectorAll('li[data-app]').forEach((li) => {
        const ok = matches(li, words);
        li.classList.toggle('filtered', !ok);
        if (ok) { any = true; if (s.dataset.repo !== undefined) shown.add(li.dataset.app); }
      });
      s.classList.toggle('filtered', active && !any);
    });
    count.textContent = active ? shown.size + (shown.size === 1 ? ' app' : ' apps') : '';
    none.hidden = !active || shown.size > 0;
  }
  function sync() {
    const next = new URLSearchParams(location.search);
    const q = input.value.trim();
    if (q) next.set('q', q); else next.delete('q');
    groups.forEach((g) => {
      const key = g.dataset.filter, v = Array.from(chosen[key]);
      if (v.length) next.set(key, v.join(',')); else next.delete(key);
    });
    const query = next.toString();
    history.replaceState(null, '', location.pathname + (query ? '?' + query : '') + location.hash);
  }
  input.addEventListener('input', () => { apply(); sync(); });
  form.addEventListener('click', (e) => {
    const b = e.target.closest('button.chip'); if (!b) return;
    const set = chosen[b.closest('.chips').dataset.filter];
    if (set.has(b.dataset.value)) set.delete(b.dataset.value); else set.add(b.dataset.value);
    b.setAttribute('aria-pressed', set.has(b.dataset.value) ? 'true' : 'false');
    apply(); sync();
  });
  input.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && input.value) { input.value = ''; apply(); sync(); }
  });
  root.addEventListener('sim-rendered', apply);
  apply();
})();
