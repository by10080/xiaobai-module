(function(){
  function clean(s){ return (s || '').replace(/\s+/g, ' ').trim(); }

  // ===== v1.5：文本上限（原来的 300 / 600 / 4000 会把阅读理解、长选项截断） =====
  var CAP_TITLE = 12000;
  var CAP_OPTION = 4000;
  var CAP_MATERIAL = 6000;
  var CAP_PAGE_TEXT = 40000;

  function clampText(s, cap){
    if (s === null || s === undefined) return '';
    s = String(s);
    return s.length > cap ? s.substring(0, cap) : s;
  }
  // 稳定 qid：<前缀><docIndex>_<题序号>-<题干hash8>；同一页两次抽取得到同一个 id，
  // 这样 Java 侧的 ANSWERED / RECHECKED 才能命中，同屏多题不会重复答同一题。
  var qidSeen = {};
  function hash8(s){
    var t = String(s || '').replace(/\s+/g, '').toLowerCase();
    var h = 5381;
    for (var i = 0; i < t.length; i++) {
      h = ((h * 33) ^ t.charCodeAt(i)) >>> 0;
    }
    return ('00000000' + h.toString(16)).slice(-8);
  }
  function makeQid(prefix, docIndex, ordinal, title){
    var base = prefix + docIndex + '_' + ordinal + '-' + hash8(title);
    var id = base;
    var n = 1;
    while (qidSeen[id]) { n++; id = base + '-' + n; }
    qidSeen[id] = true;
    return id;
  }

  // ===== v1.5：材料（阅读理解文章）抓取 =====
  var MATERIAL_SELECTORS = 'div.mark_material, .mark_material, .material, .read-content, '
      + '[class*="material"], [class*="passage"], [class*="reading"], [class*="article"], '
      + '[class*="ReadContent"], [class*="readContent"], [class*="contentText"]';

  function containsOptionEl(el){
    try {
      if (!el || !el.querySelector) return false;
      return !!el.querySelector('.answerBg, .stem_answer, ul.Zy_ulTop, .num_option, [role="radio"], [role="checkbox"]');
    } catch(e) { return false; }
  }
  function containsQuestionEl(el){
    try {
      if (!el || !el.querySelector) return false;
      return !!el.querySelector('div.TiMu, div.questionLi, .question-item, .exam-question');
    } catch(e) { return false; }
  }
  function collectMaterialCandidates(doc){
    var out = [];
    try {
      var list = doc.querySelectorAll(MATERIAL_SELECTORS);
      for (var i = 0; i < list.length && i < 200; i++) {
        var el = list[i];
        if (!visible(el)) continue;
        if (containsOptionEl(el)) continue;
        if (containsQuestionEl(el)) continue;
        var text = clean(el.innerText || el.textContent || '');
        if (text.length < 200) continue;
        var cls = '';
        try { cls = String(el.className || '') + '/' + (el.tagName || ''); } catch(e) { cls = '?'; }
        out.push({el: el, text: clampText(text, CAP_MATERIAL), from: cls.substring(0, 48)});
      }
    } catch(e) {}
    return out;
  }
  function precedesDoc(a, b){
    try {
      if (!a || !b || a === b) return false;
      if (a.contains && a.contains(b)) return false;
      return (a.compareDocumentPosition(b) & 4) !== 0;
    } catch(e) { return false; }
  }
  function materialOf(qEl, candidates){
    var best = null;
    for (var i = 0; i < candidates.length; i++) {
      if (precedesDoc(candidates[i].el, qEl)) best = candidates[i];
    }
    if (best) return best;
    var n = qEl ? qEl.previousElementSibling : null;
    var tried = 0;
    while (n && tried < 8) {
      tried++;
      if (visible(n) && !containsOptionEl(n) && !containsQuestionEl(n)) {
        var t = clean(n.innerText || n.textContent || '');
        if (t.length >= 200) {
          return {el: n, text: clampText(t, CAP_MATERIAL),
                  from: 'prev-sibling/' + (n.className || n.tagName || '')};
        }
      }
      n = n.previousElementSibling;
    }
    return null;
  }
  // 选项卡片不能跨题：命中别的选项、或文本明显大于选项本身 → 收窄回选项字母节点
  function narrowCard(cardEl, optEl, siblingLetterEls, optText){
    var n = cardEl || optEl;
    try {
      for (var i = 0; i < siblingLetterEls.length; i++) {
        var e = siblingLetterEls[i];
        if (e === optEl) continue;
        if (n !== e && n.contains && n.contains(e)) { n = optEl; break; }
      }
    } catch(e) { n = optEl; }
    try {
      if (n !== optEl && optText && optText.length > 0) {
        var t = clean(n.innerText || n.textContent || '');
        if (t.length > optText.length * 2 + 200) n = optEl;
      }
    } catch(e) {}
    return n || optEl;
  }
  // 解析一段文本序列里的选项（A 起、连续字母），标记只落在这一题的选项上
  function buildOptionBlock(items, from, end, qid){
    var entries = [];
    var idx = from;
    var lastEl = null;
    while (idx < end) {
      var L = letterOnly(items[idx].text);
      if (!L) { idx++; continue; }
      var parts = [];
      var next = idx + 1;
      while (next < end && !letterOnly(items[next].text)) {
        if (markerType(items[next].text)) break;
        if (looksLikeQuestionStart(items[next].text)) break;
        if (items[next].text.length > 400) break;
        parts.push(items[next].text);
        next++;
      }
      var tv = items[idx].el;
      lastEl = tv;
      var txt = clean(parts.join(' '));
      if (!txt) txt = L;
      txt = clampText(txt, CAP_OPTION);
      var card = optionContainer(tv, txt);
      var isSel = selected(card) || selectedUp(tv);
      entries.push({letter: L, text: txt, el: tv, card: card, selected: isSel});
      idx = next;
    }
    var letterEls = [];
    for (var i = 0; i < entries.length; i++) letterEls.push(entries[i].el);
    var options = [];
    var selAny = false;
    for (var k = 0; k < entries.length; k++) {
      var e = entries[k];
      var mark = narrowCard(e.card, e.el, letterEls, e.text);
      try { mark.setAttribute('data-xiaobai-opt', qid + '|' + e.letter); } catch(err) {}
      try { e.el.setAttribute('data-xiaobai-opt-letter', qid + '|' + e.letter); } catch(err) {}
      if (e.selected) selAny = true;
      options.push({letter: e.letter, text: e.text, selected: e.selected});
    }
    return {options: options, selected: selAny, lastEl: lastEl, end: idx};
  }
  function visible(el){
    if (!el) return false;
    try {
      var r = el.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) return false;
      var win = el.ownerDocument && el.ownerDocument.defaultView;
      if (win) {
        var cs = win.getComputedStyle(el);
        if (cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.opacity === '0')) return false;
      }
      return true;
    } catch(e) { return true; }
  }
  function countVisuals(el){
    if (!el) return 0;
    var n = 0;
    try {
      var list = el.querySelectorAll('img, svg, canvas, mjx-container, .MathJax, .kfformula');
      for (var i=0; i<list.length; i++) {
        var e = list[i];
        if (!visible(e)) continue;
        if ((e.tagName || '').toUpperCase() === 'IMG') {
          var r = e.getBoundingClientRect();
          if (r.width > 8 && r.height > 8) n++;
        } else {
          n++;
        }
      }
    } catch(e) {}
    return n;
  }
  function hasLargeVisual(root){
    if (!root) return false;
    var list = [];
    try {
      list = root.querySelectorAll('img, svg, canvas, mjx-container, .MathJax, .kfformula');
    } catch(e) {}
    for (var i=0; i<list.length; i++) {
      var e = list[i];
      if (!visible(e)) continue;
      var r = e.getBoundingClientRect();
      if (r && r.width >= 100 && r.height >= 100) return true;
    }
    try {
      var all = root.querySelectorAll('*');
      for (var j=0; j<all.length; j++) {
        if (all[j].shadowRoot && hasLargeVisual(all[j].shadowRoot)) return true;
      }
    } catch(e) {}
    return false;
  }
  function isNoiseText(s){
    var t = clean(s);
    if (!t) return true;
    if (/^(上一题|下一题|答题卡|标记|提交|交卷|保存|开始答题|返回|关闭|确定|取消|已答|未答|已答对|已答错|已交卷|未交卷)$/.test(t)) return true;
    if (/^(上一题|下一题|答题卡)/.test(t)) return true;
    if (/^\d+\s*\/\s*\d+$/.test(t)) return true;
    if (/^\d{1,2}[:：]\d{2}/.test(t)) return true;
    if (/^\d{1,2}'\d{1,2}"/.test(t)) return true;
    if (/^[\u4e00-\u9fa5]{2,4}\s*\d{8,}$/.test(t)) return true;
    if (/^第?\s*\d+\s*题$/.test(t)) return true;
    return false;
  }
  function commonAncestor(a,b){
    var n = a;
    while (n) {
      var m = b;
      while (m) {
        if (n === m) return n;
        m = m.parentElement;
      }
      n = n.parentElement;
    }
    return null;
  }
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
  function letterOf(opt){
    try {
      var n = opt.querySelector('.num_option, .option-letter, .letter');
      var s = n ? clean(n.innerText) : '';
      if (!s) {
        var t = clean(opt.innerText);
        var m = t.match(/^\s*([A-Ha-h])\s*(?:[\.、:：]|$)/);
        if (m) s = m[1];
      }
      if (s.length > 1) {
        var m2 = s.match(/^\s*([A-Ha-h])(?:\s|[\.、:：]|$)/);
        if (m2) s = m2[1]; else s = s.charAt(0);
      }
      return s.toUpperCase();
    } catch(e) { return ''; }
  }
  function optionCard(opt){
    var n = opt;
    for (var i=0; i<8 && n; i++) {
      try {
        var cls = ' ' + (n.className || '') + ' ';
        var tag = (n.tagName || '').toUpperCase();
        var role = '';
        try { role = n.getAttribute('role') || ''; } catch(e) {}
        if (/answerBg|answer-item|option-item|choice-item|option-card|answer-card/.test(cls)
            || tag === 'LI' || role === 'radio' || role === 'checkbox') return n;
      } catch(e) {}
      n = n.parentElement;
    }
    return opt;
  }
  function selectedSelf(n, weak){
    try {
      var cls = ' ' + (n.className || '') + ' ';
      if (/(^|\s)(check_answer|check_answer_dx|selected|checked|cur_answer|cur_check|choosed|chosen|is-selected|is-checked)(\s|$)/.test(cls)) return true;
      if (n.getAttribute && (n.getAttribute('aria-checked') === 'true'
          || n.getAttribute('aria-selected') === 'true')) return true;
    } catch(e) {}
    return false;
  }
  function accentColor(value){
    try {
      var text = (value || '').replace(/\s+/g, '');
      var m = text.match(/^rgba?\(([^)]+)\)/);
      if (!m) return false;
      var parts = m[1].split(',');
      var alpha = parts.length > 3 ? parseFloat(parts[3]) : 1;
      if (alpha < 0.15) return false;
      var r = parseFloat(parts[0]);
      var g = parseFloat(parts[1]);
      var b = parseFloat(parts[2]);
      if (isNaN(r) || isNaN(g) || isNaN(b)) return false;
      return Math.max(r, g, b) - Math.min(r, g, b) >= 12;
    } catch(e) {}
    return false;
  }
  function visualHighlight(n){
    try {
      var st = window.getComputedStyle(n);
      return accentColor(st.backgroundColor);
    } catch(e) {}
    return false;
  }
  function selected(opt){
    try {
      var box = optionCard(opt);
      if (selectedSelf(box, true)) return true;
      var ins = box.querySelectorAll('input[type="radio"], input[type="checkbox"]');
      for (var i=0; i<ins.length; i++) if (ins[i].checked) return true;
      var all = box.querySelectorAll('*');
      for (var j=0; j<all.length && j<150; j++) {
        if (selectedSelf(all[j], false)) return true;
      }
      if (visualHighlight(box)) return true;
      try {
        var badge = box.querySelector('.num_option, .option-letter, .letter, '
            + '.choice-letter, .cur_check');
        if (badge && visualHighlight(badge)) return true;
      } catch(e) {}
      var p = box.parentElement;
      for (var k=0; k<2 && p; k++) {
        if (selectedSelf(p, true)) return true;
        p = p.parentElement;
      }
    } catch(e) {}
    return false;
  }
  function optionsOf(q){
    var list = q.querySelectorAll('.stem_answer .answerBg');
    if (!list || !list.length) list = q.querySelectorAll('.answerBg');
    if (!list || !list.length) list = q.querySelectorAll('ul.Zy_ulTop > li');
    if (!list || !list.length) list = q.querySelectorAll('[role="radio"], [role="checkbox"]');
    return list || [];
  }
  function markerType(text){
    if (!text) return '';
    if (text.indexOf('[多选题]') >= 0 || text.indexOf('【多选题】') >= 0) return '多选题';
    if (text.indexOf('[单选题]') >= 0 || text.indexOf('【单选题】') >= 0) return '单选题';
    if (text.indexOf('[判断题]') >= 0 || text.indexOf('【判断题】') >= 0) return '判断题';
    if (text.indexOf('多选题') >= 0) return '多选题';
    if (text.indexOf('单选题') >= 0) return '单选题';
    if (text.indexOf('判断题') >= 0) return '判断题';
    return '';
  }
  function letterOnly(text){
    if (!text) return '';
    var t = text.replace(/\s+/g, '').toUpperCase();
    var m = t.match(/^([A-H])(?:[\.、:：．])?$/);
    return m ? m[1] : '';
  }
  function selectedUp(el){
    var n = el;
    for (var i=0; i<2 && n; i++) {
      try { if (selected(n)) return true; } catch(e) {}
      n = n.parentElement;
    }
    return false;
  }
  function optionContainer(el, text){
    var n = el;
    var vw = 400;
    try {
      var win = el.ownerDocument && el.ownerDocument.defaultView;
      if (win && win.innerWidth) vw = win.innerWidth;
    } catch(e) {}
    for (var i=0; i<9 && n; i++) {
      try {
        var t = clean(n.innerText || n.textContent || '');
        if (text && text.length > 1 && t.indexOf(text) >= 0) return n;
        var r = n.getBoundingClientRect();
        var cls = ' ' + (n.className || '') + ' ';
        if (!/num_option|option-letter/.test(cls)
            && r.width > Math.min(vw * 0.5, 220) && r.height > 24) {
          return n;
        }
      } catch(e) {}
      n = n.parentElement;
    }
    return el;
  }
  function imageUrlOf(el){
    try {
      if (!el) return '';
      var tag = (el.tagName || '').toUpperCase();
      if (tag === 'IMG') {
        return el.currentSrc || el.src || el.getAttribute('src') || '';
      }
      if (el.querySelector) {
        var img = el.querySelector('img');
        if (img) return img.currentSrc || img.src || img.getAttribute('src') || '';
      }
    } catch(e) {}
    return '';
  }
  function collectImageCandidates(root){
    var found = [];
    var seen = [];
    function add(el){
      try {
        if (!el || !visible(el)) return;
        var tag = (el.tagName || '').toUpperCase();
        if (tag !== 'IMG') return;
        var src = el.currentSrc || el.src || el.getAttribute('src') || '';
        if (!src) return;
        if (src.indexOf('http://') !== 0
            && src.indexOf('https://') !== 0
            && src.indexOf('data:image/') !== 0) return;
        var r = el.getBoundingClientRect();
        var w = Math.max(r.width, el.naturalWidth || 0);
        var h = Math.max(r.height, el.naturalHeight || 0);
        if (w < 80 || h < 80) return;
        if (seen.indexOf(src) >= 0) return;
        seen.push(src);
        found.push({url: src, area: w * h});
      } catch(e) {}
    }
    function scan(r){
      if (!r) return;
      try {
        var imgs = r.querySelectorAll ? r.querySelectorAll('img') : [];
        for (var i=0; i<imgs.length; i++) add(imgs[i]);
      } catch(e) {}
      try {
        var all = r.querySelectorAll ? r.querySelectorAll('*') : [];
        for (var j=0; j<all.length; j++) {
          if (all[j].shadowRoot) scan(all[j].shadowRoot);
        }
      } catch(e) {}
    }
    scan(root);
    found.sort(function(a,b){ return b.area - a.area; });
    return found;
  }
  function collectImageUrls(root){
    var found = collectImageCandidates(root);
    var urls = [];
    for (var i=0; i<found.length && i<4; i++) urls.push(found[i].url);
    return urls;
  }
  function collectWindowImageUrls(){
    var found = [];
    var seen = [];
    walk(window, [], function(doc){
      var list = collectImageCandidates(doc.body || doc.documentElement);
      for (var i=0; i<list.length; i++) {
        if (seen.indexOf(list[i].url) >= 0) continue;
        seen.push(list[i].url);
        found.push(list[i]);
      }
    });
    found.sort(function(a,b){ return b.area - a.area; });
    var urls = [];
    for (var j=0; j<found.length && j<4; j++) urls.push(found[j].url);
    return urls;
  }
  function collectTextItems(doc){
    var items = [];
    var body = doc.body || doc.documentElement;
    if (!body) return items;
    var walker = doc.createTreeWalker(body, 4, null, false);
    var node;
    while ((node = walker.nextNode())) {
      var parent = node.parentElement;
      if (!parent) continue;
      var tag = (parent.tagName || '').toUpperCase();
      if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'NOSCRIPT' || tag === 'TEXTAREA') continue;
      var text = clean(node.nodeValue);
      if (!text) continue;
      if (isNoiseText(text)) continue;
      if (!visible(parent)) continue;
      items.push({text: text, el: parent});
    }
    return items;
  }
  function genericExtract(){
    var result = [];
    var seen2 = [];
    var gc = 0;
    var docOrd = 0;
    walk(window, seen2, function(doc){
      var dIdx = ++docOrd;
      var items = collectTextItems(doc);
      if (!items.length) return;
      var candidates = collectMaterialCandidates(doc);
      var markers = [];
      for (var i=0; i<items.length; i++) {
        if (markerType(items[i].text)) markers.push(i);
      }
      if (markers.length) {
        for (var mi=0; mi<markers.length; mi++) {
          var start = markers[mi];
          var end = (mi + 1 < markers.length) ? markers[mi + 1] : items.length;
          var mtype = markerType(items[start].text);
          var first = -1;
          for (var a=start+1; a<end; a++) {
            if (letterOnly(items[a].text) === 'A') {
              var hasB = false;
              for (var b=a+1; b<end; b++) {
                if (letterOnly(items[b].text) === 'B') { hasB = true; break; }
                if (letterOnly(items[b].text) === 'A') break;
              }
              if (hasB) { first = a; break; }
            }
          }
          if (first < 0) continue;
          var titleParts = [];
          for (var t=start; t<first; t++) titleParts.push(items[t].text);
          var title = clampText(clean(titleParts.join(' ')), CAP_TITLE);
          if (!title) continue;
          var qid = makeQid('g', dIdx, ++gc, title);
          var blk = buildOptionBlock(items, first, end, qid);
          if (blk.options.length >= 2) {
            var multi = /多选/.test(mtype);
            var isJudge = /判断/.test(mtype);
            if (isJudge) multi = false;
            var anc = blk.lastEl ? commonAncestor(items[start].el, blk.lastEl) : null;
            var mat = materialOf(items[start].el, candidates);
            if (mat && title.indexOf(mat.text) >= 0) mat = null;
            result.push({id: qid, title: title, type: isJudge ? 'judge' : (multi ? 'multi' : 'single'),
              selected: blk.selected, options: blk.options,
              material: mat ? mat.text : '', materialFrom: mat ? mat.from : '',
              hasImages: anc ? countVisuals(anc) > 0 : false,
              imageUrls: anc ? collectImageUrls(anc) : []});
          }
        }
      } else {
        // 无题型标记：按「A→B 连续字母组」切题 —— 整页多题时按题目顺序切，不串
        var starts = [];
        for (var ia=0; ia<items.length; ia++) {
          if (letterOnly(items[ia].text) !== 'A') continue;
          var foundB = false;
          for (var ib=ia+1; ib<items.length; ib++) {
            var lb = letterOnly(items[ib].text);
            if (lb === 'B') { foundB = true; break; }
            if (lb === 'A' || markerType(items[ib].text)) break;
          }
          if (foundB) starts.push(ia);
        }
        var prevEnd = 0;
        for (var si=0; si<starts.length; si++) {
          var gs = starts[si];
          var ge = (si + 1 < starts.length) ? starts[si + 1] : items.length;
          var tparts = [];
          for (var tt=prevEnd; tt<gs; tt++) tparts.push(items[tt].text);
          var title2 = clampText(clean(tparts.join(' ')), CAP_TITLE);
          var qid2 = makeQid('g', dIdx, ++gc, title2);
          var blk2 = buildOptionBlock(items, gs, ge, qid2);
          prevEnd = blk2.end;
          if (!title2) continue;
          if (blk2.options.length >= 2) {
            var anc2 = blk2.lastEl ? commonAncestor(items[gs].el, blk2.lastEl) : null;
            var mat2 = materialOf(items[gs].el, candidates);
            if (mat2 && title2.indexOf(mat2.text) >= 0) mat2 = null;
            result.push({id: qid2, title: title2, type: 'single',
              selected: blk2.selected, options: blk2.options,
              material: mat2 ? mat2.text : '', materialFrom: mat2 ? mat2.from : '',
              hasImages: anc2 ? countVisuals(anc2) > 0 : false,
              imageUrls: anc2 ? collectImageUrls(anc2) : []});
          }
        }
      }
    });
    return result;
  }
  function essayTypeText(text){
    if (!text) return false;
    return text.indexOf('简答题') >= 0 || text.indexOf('简答') >= 0
        || text.indexOf('问答题') >= 0 || text.indexOf('问答') >= 0
        || text.indexOf('论述题') >= 0 || text.indexOf('论述') >= 0
        || text.indexOf('解答题') >= 0 || text.indexOf('解答') >= 0
        || text.indexOf('计算题') >= 0 || text.indexOf('计算') >= 0
        || text.indexOf('名词解释') >= 0
        || text.indexOf('材料分析') >= 0 || text.indexOf('案例分析') >= 0
        || text.indexOf('应用题') >= 0 || text.indexOf('主观题') >= 0;
  }
  function fillKind(text){
    if (!text) return '';
    var t = text.replace(/\s+/g, '');
    if (t.length > 40) return '';
    if (t.indexOf('填空题') >= 0) return '填空题';
    if (t.indexOf('简答题') >= 0 || t.indexOf('问答题') >= 0
        || t.indexOf('论述题') >= 0 || t.indexOf('解答题') >= 0
        || t.indexOf('计算题') >= 0 || t.indexOf('名词解释') >= 0
        || t.indexOf('材料分析') >= 0 || t.indexOf('案例分析') >= 0
        || t.indexOf('应用题') >= 0 || t.indexOf('主观题') >= 0) {
      return '简答题';
    }
    if (t.indexOf('单选题') >= 0) return '单选题';
    if (t.indexOf('多选题') >= 0) return '多选题';
    if (t.indexOf('判断题') >= 0) return '判断题';
    if (t.length <= 20 && t.indexOf('填空') >= 0) return '填空题';
    if (t.length <= 20 && essayTypeText(t)) return '简答题';
    return '';
  }
  function fieldHint(el){
    if (!el || !el.getAttribute) return '';
    try {
      return clean((el.getAttribute('placeholder') || '') + ' '
          + (el.getAttribute('aria-label') || '') + ' '
          + (el.getAttribute('data-placeholder') || '') + ' '
          + (el.getAttribute('title') || ''));
    } catch(e) { return ''; }
  }
  function isSearchHintField(el){
    var h = fieldHint(el);
    return h.length > 0 && /搜索|查找|用户名|密码|验证码/.test(h);
  }
  function isAnswerHintField(el){
    var h = fieldHint(el);
    if (!h || isSearchHintField(el)) return false;
    return /答案|作答|简答|问答|论述|解答|填空/.test(h);
  }
  function isRichTextField(el){
    if (!el) return false;
    try {
      var tag = (el.tagName || '').toUpperCase();
      if (isContentEditableElement(el) || tag === 'TEXTAREA') return true;
      var role = (el.getAttribute('role') || '').toLowerCase();
      if (role === 'textbox' || el.getAttribute('aria-multiline') === 'true') return true;
    } catch(e) {}
    return false;
  }
  function clearBlankAttrs(root){
    if (!root) return;
    try {
      var old = root.querySelectorAll('[data-xiaobai-blank]');
      for (var oi=0; oi<old.length; oi++) old[oi].removeAttribute('data-xiaobai-blank');
      var all = root.querySelectorAll('*');
      for (var aj=0; aj<all.length; aj++) {
        if (all[aj].shadowRoot) clearBlankAttrs(all[aj].shadowRoot);
      }
    } catch(e) {}
  }
  function looksLikeQuestionStart(text){
    if (!text) return false;
    var t = text.replace(/^\s+/, '');
    return /^\d+\s*[、.．]/.test(t);
  }
  function isBlankLabel(text){
    if (!text) return false;
    var t = text.replace(/\s+/g, '');
    return /^第\d+空[：:]?$/.test(t);
  }
  function isContentEditableElement(el){
    try {
      var contentDoc = el.ownerDocument;
      if (contentDoc && contentDoc.designMode === 'on') return true;
      if (el.isContentEditable) return true;
      var a = el.getAttribute ? el.getAttribute('contenteditable') : null;
      if (a !== null && a !== undefined) {
        var v = String(a).toLowerCase();
        if (v === '' || v === 'true' || v === 'plaintext-only') return true;
      }
    } catch(e) {}
    return false;
  }
  function isFillField(el){
    if (!el || !visible(el)) return false;
    try {
      if (isContentEditableElement(el)) return true;
      var role = (el.getAttribute('role') || '').toLowerCase();
      if (role === 'textbox' || el.getAttribute('aria-multiline') === 'true') {
        if (el.getAttribute('aria-readonly') === 'true'
            || el.getAttribute('aria-disabled') === 'true') return false;
        if (el.hasAttribute('readonly') || el.disabled) return false;
        try {
          if (el.querySelector
              && el.querySelector('textarea, input, [contenteditable]')) return false;
        } catch(e) {}
        return true;
      }
      var tag = (el.tagName || '').toUpperCase();
      if (tag === 'TEXTAREA') return !el.disabled && !el.readOnly;
      if (tag !== 'INPUT') return false;
      var type = (el.getAttribute('type') || 'text').toLowerCase();
      if (type === 'hidden' || type === 'button' || type === 'submit'
          || type === 'reset' || type === 'checkbox' || type === 'radio'
          || type === 'file' || type === 'password' || type === 'search'
          || type === 'image' || type === 'color' || type === 'range') return false;
      return !el.disabled && !el.readOnly;
    } catch(e) { return false; }
  }
  function fillSequence(win){
    var seq = [];
    var seenDocs = [];
    function visit(node){
      if (!node) return;
      if (node.nodeType === 3) {
        var parent = node.parentElement;
        if (!parent) return;
        var tag = (parent.tagName || '').toUpperCase();
        if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'NOSCRIPT' || tag === 'TEXTAREA') return;
        var text = clean(node.nodeValue);
        if (text && !isNoiseText(text) && visible(parent)) {
          seq.push({kind:'text', text:text, el:parent});
        }
        return;
      }
      if (node.nodeType === 11) {
        for (var si=0; si<node.childNodes.length; si++) visit(node.childNodes[si]);
        return;
      }
      if (node.nodeType !== 1) return;
      var tag2 = (node.tagName || '').toUpperCase();
      if (tag2 === 'SCRIPT' || tag2 === 'STYLE' || tag2 === 'NOSCRIPT') return;
      if (tag2 === 'IFRAME' || tag2 === 'FRAME') {
        try {
          var frameDoc = node.contentDocument;
          if (frameDoc && seenDocs.indexOf(frameDoc) < 0 && visible(node)) {
            seenDocs.push(frameDoc);
            var frameBody = frameDoc.body || frameDoc.documentElement;
            if (frameBody) visit(frameBody);
          }
        } catch(e) {}
        return;
      }
      if (isFillField(node)) {
        if (!isSearchHintField(node)) seq.push({kind:'input', el:node});
        return;
      }
      if (tag2 === 'IMG' || tag2 === 'SVG' || tag2 === 'CANVAS'
          || tag2 === 'MJX-CONTAINER') {
        if (visible(node)) seq.push({kind:'image', el:node});
        return;
      }
      try {
        if (node.shadowRoot) visit(node.shadowRoot);
      } catch(e) {}
      for (var i=0; i<node.childNodes.length; i++) visit(node.childNodes[i]);
    }
    try {
      var topDoc = win && win.document;
      if (topDoc) {
        seenDocs.push(topDoc);
        visit(topDoc.body || topDoc.documentElement);
      }
    } catch(e) {}
    return seq;
  }
  function sortFields(list){
    if (!list || list.length < 2) return list;
    return list.slice().sort(function(a,b){
      var ra = null;
      var rb = null;
      try { ra = a.getBoundingClientRect(); } catch(e) {}
      try { rb = b.getBoundingClientRect(); } catch(e) {}
      if (!ra || !rb) return 0;
      var tol = Math.max(8, Math.min(ra.height, rb.height) * 0.5);
      if (Math.abs(ra.top - rb.top) > tol) return ra.top - rb.top;
      return ra.left - rb.left;
    });
  }
  function fillExtract(){
    var result = [];
    var seen2 = [];
    var fc = 0;
    walk(window, seen2, function(doc){
      clearBlankAttrs(doc);
    });
    var seq = fillSequence(window);
    var i = 0;
    while (i < seq.length) {
        if (seq[i].kind !== 'text' || !fillKind(seq[i].text)) { i++; continue; }
        var fillType = fillKind(seq[i].text);
        var isEssay = fillType === '简答题';
        var end = i + 1;
        while (end < seq.length) {
          if (seq[end].kind === 'text' && fillKind(seq[end].text)) break;
          end++;
        }
        var starts = [];
        for (var s=i+1; s<end; s++) {
          if (seq[s].kind === 'text' && looksLikeQuestionStart(seq[s].text)) starts.push(s);
        }
        if (!starts.length) starts.push(i);
        for (var si=0; si<starts.length; si++) {
          var qStart = starts[si];
          var qEnd = (si + 1 < starts.length) ? starts[si+1] : end;
          var inputs = [];
          var firstInput = -1;
          var hasImages = false;
          var imageUrls = [];
          for (var k=qStart; k<qEnd; k++) {
            if (seq[k].kind === 'image') {
              hasImages = true;
              var imageUrl = imageUrlOf(seq[k].el);
              if (imageUrl) imageUrls.push(imageUrl);
            }
            if (seq[k].kind === 'input') {
              if (firstInput < 0) firstInput = k;
              inputs.push(seq[k].el);
            }
          }
          inputs = sortFields(inputs);
          if (!inputs.length || firstInput < 0) continue;
          var titleParts = [];
          for (var t=qStart; t<firstInput; t++) {
            if (seq[t].kind !== 'text') continue;
            if (isBlankLabel(seq[t].text)) continue;
            titleParts.push(seq[t].text);
          }
          var title = clean(titleParts.join(' '));
          if (!title) continue;
          if (isEssay && inputs.length > 1) {
            var preferred = null;
            for (var pi=0; pi<inputs.length; pi++) {
              try {
                var ptag = (inputs[pi].tagName || '').toUpperCase();
                if (inputs[pi].isContentEditable || ptag === 'TEXTAREA') {
                  preferred = inputs[pi];
                  break;
                }
              } catch(e) {}
            }
            inputs = [preferred || inputs[0]];
          }
          var qid = makeQid('f', 0, ++fc, title);
          var filledCount = 0;
          var values = [];
          for (var j=0; j<inputs.length; j++) {
            var val = '';
            try {
              val = isContentEditableElement(inputs[j])
                      ? (inputs[j].textContent || '')
                      : (inputs[j].value || '');
            } catch(e) {}
            values.push(clean(val));
            if (clean(val)) filledCount++;
            try { inputs[j].setAttribute('data-xiaobai-blank', qid + '|' + j); } catch(e) {}
          }
          result.push({id: qid, title: title, type: isEssay ? 'essay' : 'fill',
            blanks: inputs.length, selected: filledCount >= inputs.length,
            options: [], values: values, hasImages: hasImages,
            imageUrls: imageUrls});
        }
        i = end;
    }
    return result;
  }
  function collectLooseFields(root, out){
    if (!root) return;
    try {
      if (root.designMode === 'on' && root.body && isFillField(root.body)
          && out.indexOf(root.body) < 0) {
        out.push(root.body);
      }
    } catch(e) {}
    try {
      var list = root.querySelectorAll('textarea, input, [contenteditable], [role="textbox"], [aria-multiline="true"]');
      for (var i=0; i<list.length; i++) {
        if (isFillField(list[i]) && !isSearchHintField(list[i])
            && out.indexOf(list[i]) < 0) out.push(list[i]);
      }
    } catch(e) {}
    try {
      var all = root.querySelectorAll('*');
      for (var j=0; j<all.length; j++) {
        var sr = all[j].shadowRoot;
        if (sr) collectLooseFields(sr, out);
      }
    } catch(e) {}
  }
  function looseFillExtract(allowUnlabeled){
    var fields = [];
    var seen = [];
    walk(window, seen, function(doc){ collectLooseFields(doc, fields); });
    if (!fields.length) return [];
    for (var fi=fields.length-1; fi>=0; fi--) {
      var nestedField = false;
      for (var fj=0; fj<fields.length; fj++) {
        if (fi !== fj && fields[fi].contains && fields[fi].contains(fields[fj])) {
          nestedField = true;
          break;
        }
      }
      if (nestedField) fields.splice(fi, 1);
    }
    for (var mf=fields.length-1; mf>=0; mf--) {
      try {
        if (fields[mf].getAttribute
            && fields[mf].getAttribute('data-xiaobai-blank')) {
          fields.splice(mf, 1);
        }
      } catch(e) {}
    }
    if (!fields.length) return [];
    var textParts = [];
    walk(window, [], function(doc){
      try { textParts.push(clean(doc.body ? doc.body.innerText : '')); } catch(e) {}
    });
    var pageText = clean(textParts.join(' '));
    if (!pageText) return [];
    var pageNorm = pageText.replace(/\s+/g, '');
    var essayWords = ['简答题','简答','问答题','问答','论述题','论述',
      '解答题','解答','计算题','计算','名词解释','材料分析题','材料分析',
      '案例分析题','案例分析','应用题','主观题'];
    var lastEssay = -1;
    for (var ew=0; ew<essayWords.length; ew++) {
      var epos = pageNorm.lastIndexOf(essayWords[ew]);
      if (epos > lastEssay) lastEssay = epos;
    }
    var lastFill = Math.max(pageNorm.lastIndexOf('填空题'),
        pageNorm.lastIndexOf('填空'));
    var essay = lastEssay >= 0 && lastEssay >= lastFill;
    var explicit = lastEssay >= 0 || lastFill >= 0;
    var hintFields = [];
    for (var hi=0; hi<fields.length; hi++) {
      if (isAnswerHintField(fields[hi])) hintFields.push(fields[hi]);
    }
    if (!explicit) {
      if (hintFields.length) {
        fields = hintFields;
        allowUnlabeled = true;
      }
      if (!allowUnlabeled) return [];
      essay = /简答|问答|论述|解答|计算|名词解释|材料分析|案例分析|应用/.test(pageNorm)
          || (fields.length === 1 && isRichTextField(fields[0]));
    }
    var title = clampText(pageText, CAP_TITLE);
    if (essay && fields.length > 1) {
      var preferred = null;
      for (var pi=0; pi<fields.length; pi++) {
        try {
          var ptag = (fields[pi].tagName || '').toUpperCase();
          if (fields[pi].isContentEditable || ptag === 'TEXTAREA') {
            preferred = fields[pi];
            break;
          }
        } catch(e) {}
      }
      fields = [preferred || fields[0]];
    }
    fields = sortFields(fields);
    var qid = makeQid('l', 0, 1, title + '|' + fields.length);
    var filledCount = 0;
    var values = [];
    for (var i=0; i<fields.length; i++) {
      var val = '';
      try {
        val = isContentEditableElement(fields[i])
                ? (fields[i].textContent || '') : (fields[i].value || '');
      } catch(e) {}
      values.push(clean(val));
      if (clean(val)) filledCount++;
      try { fields[i].setAttribute('data-xiaobai-blank', qid + '|' + i); } catch(e) {}
    }
    var imageUrls = collectWindowImageUrls();
    return [{id: qid, title: title, type: essay ? 'essay' : 'fill',
      blanks: fields.length, selected: filledCount >= fields.length,
      values: values, options: [], hasImages: imageUrls.length > 0,
      imageUrls: imageUrls}];
  }
  var qs = [];
  var seenDocs = [];
  var counter = 0;
  var docOrd = 0;
  walk(window, seenDocs, function(doc){
    var dIdx = ++docOrd;
    try {
      var old = doc.querySelectorAll('[data-xiaobai-id], [data-xiaobai-opt], [data-xiaobai-opt-letter]');
      for (var x=0; x<old.length; x++) {
        old[x].removeAttribute('data-xiaobai-id');
        old[x].removeAttribute('data-xiaobai-opt');
        old[x].removeAttribute('data-xiaobai-opt-letter');
      }
    } catch(e) {}
    var containers = [];
    try {
      var sel = doc.querySelectorAll('div.TiMu, div.questionLi, .question-item, .exam-question');
      for (var i=0; i<sel.length; i++) containers.push(sel[i]);
    } catch(e) {}
    if (!containers.length) {
      try {
        var titles = doc.querySelectorAll('.Zy_TItle, .newZy_TItle');
        for (var j=0; j<titles.length; j++) {
          var p = titles[j].closest ? titles[j].closest('div.TiMu, div.questionLi') : null;
          if (p) containers.push(p);
        }
      } catch(e) {}
    }
    var filtered = [];
    for (var f=0; f<containers.length; f++) {
      var q = containers[f];
      if (!q) continue;
      var nested = false;
      for (var g=0; g<containers.length; g++) {
        if (containers[g] !== q && containers[g].contains(q)) { nested = true; break; }
      }
      if (nested) continue;
      if (filtered.indexOf(q) >= 0) continue;
      filtered.push(q);
    }
    var candidates = collectMaterialCandidates(doc);
    for (var c=0; c<filtered.length; c++) {
      var q = filtered[c];
      if (!visible(q)) continue;
      var titleEl = q.querySelector('.Zy_TItle, .newZy_TItle, .question-title, .stem, .q_title');
      var title = clampText(clean(titleEl ? titleEl.innerText : q.innerText), CAP_TITLE);
      if (!title) continue;
      var opts = optionsOf(q);
      var options = [];
      var optEls = [];
      var selectedAny = false;
      var roleCheckbox = false;
      var typeText = '';
      try { typeText = clean(q.innerText); } catch(e) {}
      for (var k=0; k<opts.length; k++) {
        var o = opts[k];
        if (!visible(o)) continue;
        if (o !== q && q.contains && !q.contains(o)) continue;   // 选项必须落在本题块内
        var letter = letterOf(o);
        if (!letter) continue;
        var text = clean(o.innerText);
        if (!text) text = letter;
        text = clampText(text, CAP_OPTION);
        var sel = selected(o);
        if (sel) selectedAny = true;
        var role = '';
        try { role = (o.getAttribute('role') || '') + ' ' + (o.className || ''); } catch(e) {}
        if (/checkbox/i.test(role)) roleCheckbox = true;
        try { if (o.querySelector('input[type="checkbox"]')) roleCheckbox = true; } catch(e) {}
        options.push({letter: letter, text: text, selected: sel});
        optEls.push(o);
      }
      if (!options.length) continue;
      var qid = makeQid('c', dIdx, ++counter, title);
      try { q.setAttribute('data-xiaobai-id', qid); } catch(e) {}
      for (var k2=0; k2<optEls.length; k2++) {
        var o2 = optEls[k2];
        var l2 = letterOf(o2);
        if (!l2) continue;
        var mark2 = o2;
        try {
          for (var k3=0; k3<optEls.length; k3++) {
            if (k3 === k2) continue;
            if (mark2.contains(optEls[k3])) {
              var narrow = o2.querySelector('.num_option, .option-letter, .letter');
              mark2 = narrow || o2;
              break;
            }
          }
        } catch(e) {}
        try { mark2.setAttribute('data-xiaobai-opt', qid + '|' + l2); } catch(e) {}
        try {
          var letterNode = o2.querySelector('.num_option, .option-letter, .letter');
          if (letterNode) letterNode.setAttribute('data-xiaobai-opt-letter', qid + '|' + l2);
        } catch(e) {}
      }
      var type = 'single';
      if (roleCheckbox || /多选|多选题/.test(typeText)) type = 'multi';
      var isJudge = false;
      try {
        isJudge = /判断题/.test(typeText.slice(0, 40))
            || (options.length === 2
                && /^(?:[A-Ha-h][\.、:：．]?\s*)?(正确|对|√|是|真|True)/i.test(options[0].text || '')
                && /^(?:[A-Ha-h][\.、:：．]?\s*)?(错误|错|×|否|假|False)/i.test(options[1].text || ''));
      } catch(e) {}
      if (isJudge && type === 'single') type = 'judge';
      var imageUrls = collectImageUrls(q);
      var mat = materialOf(q, candidates);
      if (mat && title.indexOf(mat.text) >= 0) mat = null;
      qs.push({id: qid, title: title, type: type, selected: selectedAny,
        options: options, material: mat ? mat.text : '',
        materialFrom: mat ? mat.from : '',
        hasImages: countVisuals(q) > 0,
        imageUrls: imageUrls});
    }
  });
  if (!qs.length) qs = genericExtract();
  var fills = fillExtract();
  var loose = looseFillExtract(qs.length === 0 && !fills.length);
  if (!fills.length) fills = loose;
  else if (loose.length) fills = fills.concat(loose);
  if (fills.length) qs = qs.concat(fills);
  var out = {questions: qs};
  try { out.url = window.location.href; } catch(e) {}
  try { out.hasPageImages = hasLargeVisual(document.body); } catch(e) {}
  try {
    var pageParts = [];
    var pageSeen = [];
    walk(window, pageSeen, function(doc){
      try { pageParts.push(clean(doc.body ? doc.body.innerText : '')); } catch(e) {}
    });
    out.pageText = clampText(clean(pageParts.join(' ')), CAP_PAGE_TEXT);
  } catch(e) {}
  return JSON.stringify(out);
})();
