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
  var clicked = [];
  // 每个字母只点一次：整页多题时同一字母会在多道题里出现，只点属于本题 qid 的那一个
  var done = {};
  walk(window, [], function(doc){
    var opts = doc.querySelectorAll('[data-xiaobai-opt]');
    for (var i=0; i<opts.length; i++) {
      var attr = opts[i].getAttribute('data-xiaobai-opt') || '';
      var parts = attr.split('|');
      if (parts.length < 2) continue;
      if (parts[0] !== qid) continue;          // 严格等于本题 qid，绝不跨题
      if (letters.indexOf(parts[1]) < 0) continue;
      if (done[parts[1]]) continue;
      var owner = ownerQid(opts[i]);
      if (owner && owner !== qid) continue;    // 落在别的题块里 → 不算本题
      try {
        opts[i].click();
        done[parts[1]] = true;
        clicked.push(parts[1]);
      } catch(e) {}
    }
  });
  return JSON.stringify({found: clicked.length > 0, clicked: clicked.join('')});
})();
