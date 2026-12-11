// The index's state in this browser, in `localStorage`, each a JSON array: `sim-favourites`, the
// starred repositories (lower-case `owner/repo`), which go first in the order they were starred;
// `sim-app-favourites`, the starred app ids, repeated in the "Favourite apps" row; and
// `sim-expanded`, the repositories shown with their details.
(() => {
  const root = document.getElementById('sim-repos');
  const favRow = document.getElementById('sim-fav-apps');
  const sections = Array.from(root.querySelectorAll('section.repo[data-repo]'));
  function load(key) {
    try { const v = JSON.parse(localStorage.getItem(key) || '[]'); return Array.isArray(v) ? v : []; }
    catch (_) { return []; }
  }
  function save(key, v) { try { localStorage.setItem(key, JSON.stringify(v)); } catch (_) {} }
  function toggle(list, item) { return list.includes(item) ? list.filter((x) => x !== item) : list.concat([item]); }
  let favs = load('sim-favourites'), appFavs = load('sim-app-favourites'), open = load('sim-expanded');
  function star(b, on) {
    b.setAttribute('aria-pressed', on ? 'true' : 'false'); b.textContent = on ? '★' : '☆';
    b.title = on ? 'Unfavourite' : 'Favourite';
  }
  function render() {
    sections.forEach((s) => {
      const b = s.querySelector('h2 button.fav'); if (b) star(b, favs.includes(s.dataset.repo));
      const expanded = open.includes(s.dataset.repo);
      s.classList.toggle('open', expanded);
      s.querySelector('ul.apps').hidden = !expanded;
      s.querySelector('ul.strip').hidden = expanded;
      const t = s.querySelector('button.toggle');
      t.setAttribute('aria-expanded', expanded ? 'true' : 'false');
      t.textContent = expanded ? '▴' : '▾';
      t.title = expanded ? 'Collapse' : 'Details'; t.setAttribute('aria-label', t.title);
    });
    root.querySelectorAll('button.app-fav').forEach((b) => star(b, appFavs.includes(b.dataset.app)));
    const rank = (s) => { const i = favs.indexOf(s.dataset.repo); return i < 0 ? favs.length + sections.indexOf(s) : i; };
    sections.slice().sort((a, b) => rank(a) - rank(b)).forEach((s) => root.appendChild(s));
    const row = favRow.querySelector('ul.strip');
    row.textContent = '';
    appFavs.forEach((id) => {
      const tile = root.querySelector('section.repo[data-repo] li.tile[data-app="' + CSS.escape(id) + '"]');
      if (!tile) return;
      const copy = tile.cloneNode(true);
      star(copy.querySelector('button.app-fav'), true);
      row.appendChild(copy);
    });
    favRow.hidden = !row.children.length;
    root.dispatchEvent(new Event('sim-rendered'));
  }
  root.addEventListener('click', (e) => {
    const t = e.target.closest('button.toggle');
    if (t) { open = toggle(open, t.closest('section.repo').dataset.repo); save('sim-expanded', open); render(); return; }
    const b = e.target.closest('button.fav'); if (!b) return;
    if (b.classList.contains('app-fav')) { appFavs = toggle(appFavs, b.dataset.app); save('sim-app-favourites', appFavs); }
    else { favs = toggle(favs, b.closest('section.repo').dataset.repo); save('sim-favourites', favs); }
    render();
  });
  render();
})();
