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
  function isEditableContent(el) {
    try {
      var contentDoc = el.ownerDocument;
      if (contentDoc && contentDoc.designMode === 'on') return true;
      if (el.isContentEditable) return true;
      var a = el.getAttribute ? el.getAttribute('contenteditable') : null;
      if (a !== null && a !== undefined) {
        var v = String(a).toLowerCase();
        if (v === '' || v === 'true' || v === 'plaintext-only') return true;
      }
      var role = el.getAttribute ? el.getAttribute('role') : null;
      if (role && role.toLowerCase() === 'textbox' && !('value' in el)) return true;
    } catch(e) {}
    return false;
  }
  function setValue(el, value) {
    try {
      el.focus({preventScroll: true});
    } catch(e) {
      try { el.focus(); } catch(e2) {}
    }
    try {
      if (isEditableContent(el)) {
        var inserted = false;
        try {
          var contentDoc = el.ownerDocument;
          var range = contentDoc.createRange();
          range.selectNodeContents(el);
          var selection = contentDoc.defaultView.getSelection();
          selection.removeAllRanges();
          selection.addRange(range);
          inserted = contentDoc.execCommand('insertText', false, value);
        } catch(e3) {}
        if (!inserted || (el.textContent || '') !== value) {
          el.textContent = value;
        }
      } else {
        var view = el.ownerDocument && el.ownerDocument.defaultView;
        var proto = null;
        if (view) {
          if (el.tagName === 'TEXTAREA') proto = view.HTMLTextAreaElement && view.HTMLTextAreaElement.prototype;
          else if (el.tagName === 'INPUT') proto = view.HTMLInputElement && view.HTMLInputElement.prototype;
        }
        var desc = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
        if (desc && desc.set) desc.set.call(el, value);
        else el.value = value;
      }
    } catch(e) {
      try { el.value = value; } catch(e2) {}
    }
    var owner = el.ownerDocument && el.ownerDocument.defaultView;
    try {
      var inputEvent = null;
      if (owner && owner.InputEvent) {
        try {
          inputEvent = new owner.InputEvent('input',
              {bubbles:true, inputType:'insertText', data:String(value)});
        } catch(e4) {}
      }
      if (!inputEvent) {
        inputEvent = owner ? new owner.Event('input', {bubbles:true})
            : new Event('input', {bubbles:true});
      }
      el.dispatchEvent(inputEvent);
    } catch(e) {}
    try {
      var changeEvent = owner ? new owner.Event('change', {bubbles:true}) : new Event('change', {bubbles:true});
      el.dispatchEvent(changeEvent);
    } catch(e) {}
    try {
      var keyEvent = owner ? new owner.KeyboardEvent('keyup', {bubbles:true, key:' '}) : new KeyboardEvent('keyup', {bubbles:true, key:' '});
      el.dispatchEvent(keyEvent);
    } catch(e) {}
    try { el.blur(); } catch(e) {}
  }
  var qid = __QID_JSON__;
  var answers = __ANSWERS_JSON__;
  var filled = 0;
  function fillMarked(root){
    if (!root) return;
    var fields;
    try { fields = root.querySelectorAll('[data-xiaobai-blank]'); } catch(e) { fields = null; }
    if (fields) {
      for (var i=0; i<fields.length; i++) {
        var attr = fields[i].getAttribute('data-xiaobai-blank') || '';
        var parts = attr.split('|');
        if (parts.length < 2 || parts[0] !== qid) continue;
        var idx = parseInt(parts[1], 10);
        if (!(idx >= 0) || idx >= answers.length) continue;
        setValue(fields[i], String(answers[idx] == null ? '' : answers[idx]));
        filled++;
      }
    }
    try {
      var all = root.querySelectorAll('*');
      for (var j=0; j<all.length; j++) {
        if (all[j].shadowRoot) fillMarked(all[j].shadowRoot);
      }
    } catch(e) {}
  }
  walk(window, [], function(doc){
    fillMarked(doc);
  });
  return JSON.stringify({found: filled > 0, filled: filled});
})();
