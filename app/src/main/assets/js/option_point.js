(function(){
  function walk(win, seen, fn){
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
  function frameOffset(win){
    var ox = 0, oy = 0;
    try {
      var f = win && win.frameElement;
      while (f) {
        var r = f.getBoundingClientRect();
        ox += r.left;
        oy += r.top;
        var p = f.ownerDocument && f.ownerDocument.defaultView;
        f = p ? p.frameElement : null;
      }
    } catch(e) {}
    return {x: ox, y: oy};
  }
  // 找离某元素最近的 data-xiaobai-id（题块 qid）；没有就返回空串
  function ownerQid(el){
    try {
      var n = el;
      for (var i=0; i<10 && n; i++) {
        if (n.getAttribute) {
          var id = n.getAttribute('data-xiaobai-id');
          if (id) return id;
        }
        n = n.parentElement;
      }
    } catch(e) {}
    return '';
  }
  var qid = __QID_JSON__;
  var letters = __LETTERS_JSON__;
  var points = [];
  var done = {};
  var vw = 0, vh = 0;
  try {
    vw = window.innerWidth || 0;
    vh = window.innerHeight || 0;
  } catch(e) {}
  walk(window, [], function(doc){
    var win = doc.defaultView || window;
    var off = frameOffset(win);
    var opts = doc.querySelectorAll('[data-xiaobai-opt]');
    for (var i=0; i<opts.length; i++) {
      var attr = opts[i].getAttribute('data-xiaobai-opt') || '';
      var parts = attr.split('|');
      if (parts.length < 2 || parts[0] !== qid) continue;
      if (letters.indexOf(parts[1]) < 0) continue;
      if (done[parts[1]]) continue;
      var owner = ownerQid(opts[i]);
      if (owner && owner !== qid) continue;      // 落在别的题块里 → 不算本题
      // 只认属性值完全一致的字母节点，防止卡片里混着别的选项的字母节点
      var target = opts[i];
      try {
        var lns = opts[i].querySelectorAll('[data-xiaobai-opt-letter]');
        for (var li=0; li<lns.length; li++) {
          var la = lns[li].getAttribute('data-xiaobai-opt-letter') || '';
          var lp = la.split('|');
          if (lp.length >= 2 && lp[0] === qid && lp[1] === parts[1]) { target = lns[li]; break; }
        }
        var selfAttr = opts[i].getAttribute('data-xiaobai-opt-letter') || '';
        var sp = selfAttr.split('|');
        if (sp.length >= 2 && sp[0] === qid && sp[1] === parts[1]) target = opts[i];
      } catch(e) {}
      var r = target.getBoundingClientRect();
      if (!r || r.width <= 0 || r.height <= 0) continue;
      var x = r.left + r.width / 2 + off.x;
      var y = r.top + r.height / 2 + off.y;
      if (x < 0 || y < 0 || (vw > 0 && x > vw) || (vh > 0 && y > vh)) continue;
      points.push({letter: parts[1], x: x, y: y});
      done[parts[1]] = true;
    }
  });
  return JSON.stringify({vw: vw, vh: vh, points: points});
})();
