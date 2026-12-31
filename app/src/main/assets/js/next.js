(function(){
  function walk(win, seen, fn) {
    if (!win) return;
    var doc;
    try { doc = win.document; } catch(e) { return; }
    if (!doc || seen.indexOf(doc) >= 0) return;
    seen.push(doc);
    try { fn(doc); } catch(e) {}
    var frames;
    try { frames = win.frames; } catch(e) { return; }
    if (!frames) return;
    for (var i=0; i<frames.length; i++) {
      try { walk(frames[i], seen, fn); } catch(e) {}
    }
  }
  function visible(el) {
    if (!el || !el.getBoundingClientRect) return false;
    var r = el.getBoundingClientRect();
    if (!r || r.width <= 0 || r.height <= 0) return false;
    try {
      var view = el.ownerDocument && el.ownerDocument.defaultView;
      var s = view && view.getComputedStyle ? view.getComputedStyle(el) : null;
      if (s && (s.display === 'none' || s.visibility === 'hidden' || s.opacity === '0')) return false;
    } catch(e) {}
    return true;
  }
  function textOf(el) {
    var v = '';
    try {
      if (el && el.tagName === 'INPUT') v = el.value || '';
      if (!v) v = el.innerText || el.textContent || '';
    } catch(e) {}
    return String(v || '').replace(/\s+/g, '');
  }
  function disabled(el) {
    var n = el;
    for (var i=0; i<4 && n; i++) {
      try {
        if (n.disabled) return true;
        if (n.getAttribute && n.getAttribute('aria-disabled') === 'true') return true;
        var cls = (n.className && typeof n.className === 'string') ? n.className : '';
        if (cls.toLowerCase().indexOf('disabled') >= 0) return true;
      } catch(e) {}
      n = n.parentElement;
    }
    return false;
  }
  function collectAll(root, out) {
    var list;
    try { list = root.querySelectorAll('*'); } catch(e) { return; }
    for (var i=0; i<list.length; i++) {
      var el = list[i];
      out.push(el);
      try {
        if (el.shadowRoot) collectAll(el.shadowRoot, out);
      } catch(e) {}
    }
  }
  function findNext(doc, win) {
    var list = [];
    collectAll(doc, list);
    var bestOn = null;
    var bestOnLen = 1000;
    var bestOff = null;
    var bestOffLen = 1000;
    var vw = win.innerWidth || 0;
    var vh = win.innerHeight || 0;
    for (var i=0; i<list.length; i++) {
      var el = list[i];
      var tag = (el.tagName || '').toLowerCase();
      if (tag === 'html' || tag === 'body' || tag === 'script' || tag === 'style') continue;
      var t = textOf(el);
      if (!t) {
        try {
          t = (el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('title'))) || '';
          t = String(t).replace(/\s+/g, '');
        } catch(e) { t = ''; }
      }
      if (!t || t.length > 8 || t.indexOf('下一题') < 0) continue;
      if (!visible(el) || disabled(el)) continue;
      var r = el.getBoundingClientRect();
      if (!r || r.width <= 0 || r.height <= 0) continue;
      var onScreen = r.bottom > 0 && r.right > 0
          && r.top < vh && r.left < vw;
      if (onScreen) {
        if (t.length < bestOnLen) {
          bestOn = el;
          bestOnLen = t.length;
        }
      } else if (t.length < bestOffLen) {
        bestOff = el;
        bestOffLen = t.length;
      }
    }
    var best = bestOn || bestOff;
    if (!best) return null;
    var bestRect = best.getBoundingClientRect();
    if (!bestOn && bestRect) {
      try { best.scrollIntoView({block: 'center', inline: 'center'}); } catch(e) {
        try { best.scrollIntoView(); } catch(e2) {}
      }
      bestRect = best.getBoundingClientRect();
    }
    return {
      x: bestRect.left + bestRect.width / 2,
      y: bestRect.top + bestRect.height / 2,
      vw: vw,
      vh: vh
    };
  }
  function scan(win, seen) {
    if (!win) return null;
    var doc;
    try { doc = win.document; } catch(e) { return null; }
    if (!doc || seen.indexOf(doc) >= 0) return null;
    seen.push(doc);
    var found = findNext(doc, win);
    if (found) return found;
    var frames;
    try { frames = win.frames; } catch(e) { return null; }
    if (!frames) return null;
    for (var i=0; i<frames.length; i++) {
      var child = null;
      try { child = scan(frames[i], seen); } catch(e) {}
      if (child) return child;
    }
    return null;
  }
  var result = scan(window, []);
  if (!result) return JSON.stringify({found: false});
  return JSON.stringify({
    found: true,
    x: result.x,
    y: result.y,
    vw: result.vw,
    vh: result.vh
  });
})();
