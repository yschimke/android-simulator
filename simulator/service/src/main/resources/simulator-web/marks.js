// Where somebody else's input landed on a screen (an `input` event): a ring for a tap, a line for a
// swipe, else a caption. The viewer shows an agent's; the page of who only watches shows everyone's.
const SimMarks = (() => {
  'use strict';
  const NS = 'http://www.w3.org/2000/svg';
  function div(cls, text) {
    const e = document.createElement('div'); e.className = cls;
    if (text != null) e.textContent = text;
    return e;
  }
  // `screen` is the element the marks go in, `w` by `h` device pixels; `name` null for no caption.
  function show(screen, w, h, e, name) {
    const pct = (x, y) => [100 * Number(x) / w, 100 * Number(y) / h];
    let mark, at = null;
    if (e.cmd === 'swipe' && e.x1 != null && e.x2 != null) {
      const [x1, y1] = pct(e.x1, e.y1), [x2, y2] = pct(e.x2, e.y2);
      mark = document.createElementNS(NS, 'svg'); mark.setAttribute('class', 'agent-mark swipe');
      const line = document.createElementNS(NS, 'line');
      line.setAttribute('x1', x1 + '%'); line.setAttribute('y1', y1 + '%'); line.setAttribute('x2', x2 + '%'); line.setAttribute('y2', y2 + '%');
      mark.appendChild(line); at = [x2, y2];
    } else if ((e.cmd === 'tap' || e.cmd === 'longPress') && e.x != null && e.y != null) {
      at = pct(e.x, e.y); mark = div('agent-mark tap'); mark.style.left = at[0] + '%'; mark.style.top = at[1] + '%';
    }
    const marks = mark ? [mark] : [];
    if (name) {
      const what = e.cmd === 'text' ? 'typed' : e.cmd === 'key' ? 'pressed ' + [].concat(e.key).join(' ') : at ? '' : e.cmd;
      const label = div('agent-mark label' + (at ? '' : ' low'), name + (what ? ': ' + what : ''));
      if (at) { label.style.left = Math.min(80, Math.max(20, at[0])) + '%'; label.style.top = Math.min(92, at[1]) + '%'; }
      marks.push(label);
    }
    screen.querySelectorAll('.agent-mark').forEach((o) => o.remove());
    marks.forEach((o) => { o.setAttribute('aria-hidden', 'true'); screen.appendChild(o); });
    setTimeout(() => marks.forEach((o) => o.remove()), 1600);
  }
  return { show };
})();
