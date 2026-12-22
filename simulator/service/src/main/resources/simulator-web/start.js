// Shift on the index's start links (`a.run`): one device alone. The watch beside a phone starts the
// two of them, paired; while Shift is held its link, label and cue are the watch's alone
// (`data-solo`). A browser opens a Shift-click in a new window, so a plain Shift-click is followed
// here instead; with Ctrl or Command as well it is left to the browser, for a new tab.
(() => {
  const root = document.getElementById('sim-repos');
  if (!root) return;
  let held = false;
  function apply() {
    root.classList.toggle('solo', held);
    root.querySelectorAll('a.run[data-solo]').forEach((a) => {
      const mode = held ? a.dataset.solo : 'paired';
      if (a.dataset.mode === mode) return;
      const url = new URL(a.href);
      url.searchParams.set('mode', mode);
      a.setAttribute('href', url.pathname + url.search);
      a.dataset.mode = mode;
      a.setAttribute('aria-label', held ? a.dataset.soloLabel : a.dataset.pairedLabel);
    });
  }
  function hold(on) { if (on !== held) { held = on; apply(); } }
  addEventListener('keydown', (e) => hold(e.shiftKey));
  addEventListener('keyup', (e) => hold(e.shiftKey));
  // Shift pressed or let go while another window had the keyboard.
  root.addEventListener('pointermove', (e) => hold(e.shiftKey));
  addEventListener('blur', () => hold(false));
  root.addEventListener('click', (e) => {
    const a = e.target.closest('a.run[href]');
    if (!a) return;
    hold(e.shiftKey);
    if (!e.shiftKey || e.ctrlKey || e.metaKey || e.altKey) return;
    e.preventDefault();
    location.assign(a.href);
  });
  // favourites.js copies tiles as they stand.
  root.addEventListener('sim-rendered', apply);
})();
