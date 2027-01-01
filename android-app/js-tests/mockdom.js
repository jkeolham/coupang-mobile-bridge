// 테스트용 초소형 DOM. python 이 만든 트리(JSON)를 받아 querySelector 를 흉내냅니다.
(function () {
  var spec = __TREE__;
  var TITLE = __TITLE__;
  var clicks = [];
  var BLOCK = { DIV: 1, P: 1, LI: 1, UL: 1, OL: 1, H1: 1, H2: 1, H3: 1, H4: 1, SECTION: 1, ARTICLE: 1, HEADER: 1, FOOTER: 1, BR: 1, TABLE: 1, TR: 1, TD: 1, DD: 1, DL: 1, DT: 1, FORM: 1, MAIN: 1, NAV: 1 };

  function Node(n, parent) {
    this.tagName = String(n.t || 'div').toUpperCase();
    this.nodeType = 1;
    this.attrs = n.a || {};
    this.parentElement = parent;
    this.childNodes = [];
    this._text = n.x || '';
    var kids = n.c || [];
    for (var i = 0; i < kids.length; i++) {
      if (kids[i].x !== undefined) {
        this.childNodes.push({ nodeType: 3, _text: kids[i].x, childNodes: [], get textContent() { return this._text; }, get innerText() { return this._text; } });
      } else {
        this.childNodes.push(new Node(kids[i], this));
      }
    }
    // v2.18: 선언적 shadow DOM 흉내 — <template shadowrootmode="open"> 자식을 shadowRoot 로 옮깁니다.
    for (var s = this.childNodes.length - 1; s >= 0; s--) {
      var tc = this.childNodes[s];
      if (tc && tc.nodeType === 1 && tc.tagName === 'TEMPLATE' && String(tc.attrs.shadowrootmode || '').toLowerCase() === 'open') {
        this.childNodes.splice(s, 1);
        var sr = new Node({ t: '#shadow-root', a: {}, c: [] }, null);
        sr.nodeType = 11;
        sr.host = this;
        sr.__shadowRootOf = true;
        sr.childNodes = tc.childNodes;
        for (var q = 0; q < sr.childNodes.length; q++) { if (sr.childNodes[q] && sr.childNodes[q].nodeType === 1) sr.childNodes[q].parentElement = sr; }
        this.shadowRoot = sr;
      }
    }
  }
  Object.defineProperty(Node.prototype, 'className', { get: function () { return this.attrs['class'] || ''; } });
  Object.defineProperty(Node.prototype, 'id', { get: function () { return this.attrs['id'] || ''; } });
  Object.defineProperty(Node.prototype, 'textContent', {
    get: function () {
      var s = this._text || '';
      for (var i = 0; i < this.childNodes.length; i++) s += this.childNodes[i].textContent;
      return s;
    }
  });
  Object.defineProperty(Node.prototype, 'innerText', {
    get: function () {
      var out = this._text || '';
      // v2.18: 실제 Chrome 처럼 shadow host 의 innerText 에는 shadow 트리 글자도 포함됩니다.
      if (this.shadowRoot) {
        for (var s = 0; s < this.shadowRoot.childNodes.length; s++) {
          var sc = this.shadowRoot.childNodes[s];
          if (sc.nodeType === 3) out += sc.textContent;
          else out += sc.innerText;
          if (BLOCK[sc.tagName]) out += '\n';
        }
      }
      for (var i = 0; i < this.childNodes.length; i++) {
        var c = this.childNodes[i];
        out += c.innerText;
        if (BLOCK[c.tagName]) out += '\n';
      }
      return out;
    }
  });
  Object.defineProperty(Node.prototype, 'disabled', { get: function () { return this.attrs['disabled'] !== undefined; } });
  Object.defineProperty(Node.prototype, 'readOnly', { get: function () { return this.attrs['readonly'] !== undefined; } });
  Object.defineProperty(Node.prototype, 'value', { get: function () { return this.attrs['value'] || ''; } });
  Node.prototype.focus = function () { globalThis.__focus = this; };
  Node.prototype.submit = function () { globalThis.__submits.push(this); this.__submitted = true; };
  Node.prototype.requestSubmit = function () { globalThis.__submits.push(this); this.__submitted = true; };
  Node.prototype.getAttribute = function (name) {
    return this.attrs[name] === undefined ? null : this.attrs[name];
  };
  Node.prototype.setAttribute = function (name, value) { this.attrs[name] = String(value); };
  Node.prototype.hasAttribute = function (name) { return this.attrs[name] !== undefined; };
  function styleNum(st, key) {
    var m = String(st || '').match(new RegExp('(?:^|;)\\s*' + key + '\\s*:\\s*(-?[0-9.]+)px'));
    return m ? parseFloat(m[1]) : null;
  }
  Node.prototype.getBoundingClientRect = function () {
    var st = String(this.attrs['style'] || '');
    if (/display\s*:\s*none|visibility\s*:\s*hidden/.test(st) || this.attrs['hidden'] !== undefined) {
      return { width: 0, height: 0, top: 0, left: 0, bottom: 0, right: 0 };
    }
    // style="top:760px; height:56px; width:56px" 처럼 적어 두면 그 좌표를 씁니다(하단 바 검증용).
    var top = styleNum(st, 'top');
    var left = styleNum(st, 'left');
    var width = styleNum(st, 'width');
    var height = styleNum(st, 'height');
    // 부모가 top 을 명시하면(하단 바) 그 안에 놓인 것으로 근사합니다.
    var pst = '';
    try { pst = String((this.parentElement && this.parentElement.attrs && this.parentElement.attrs['style']) || ''); } catch (e) {}
    if (top === null && /top\s*:/.test(pst)) top = (styleNum(pst, 'top') || 0) + 4;
    if (top === null) top = 0;
    if (left === null) left = 0;
    if (width === null) width = 120;
    if (height === null) height = 40;
    return { width: width, height: height, top: top, left: left, bottom: top + height, right: left + width };
  };
  Node.prototype.scrollIntoView = function () {};
  Node.prototype.click = function () { clicks.push(this); this.clicked = true; };
  Node.prototype.dispatchEvent = function (ev) {
    if (ev && ev.type) {
      globalThis.__events.push({ type: ev.type, target: this });
      return true;
    }
    clicks.push(this);
    return true;
  };
  Node.prototype.matches = function (sel) {
    var groups = String(sel || '').split(',');
    for (var i = 0; i < groups.length; i++) {
      var g = groups[i].replace(/^\s+|\s+$/g, '');
      if (!g) continue;
      if (/\s/.test(g)) continue; // 조상 선택자는 matches 로 지원하지 않음(테스트는 단일 복합 선택자만 사용)
      if (matches(this, parseCompound(g))) return true;
    }
    return false;
  };
  Node.prototype.getRootNode = function () {
    var p = this;
    while (p && p.parentElement) p = p.parentElement;
    if (p && p.nodeType === 11) return p;
    return this;
  };
  Node.prototype.closest = function (sel) {
    var p = this;
    while (p) {
      if (p.nodeType === 1 && matches(p, parseCompound(sel))) return p;
      p = p.parentElement;
    }
    return null;
  };
  Node.prototype.querySelector = function (sel) { return queryAll(this, sel)[0] || null; };
  Node.prototype.querySelectorAll = function (sel) { return queryAll(this, sel); };
  Node.prototype.appendChild = function (node) { node.parentElement = this; this.childNodes.push(node); return node; };

  // ---- 선택자 엔진 ----
  function parseCompound(s) {
    var m = s.match(/^([a-zA-Z0-9*][a-zA-Z0-9_-]*)/); // v2.19: kds-fromto_1 같은 밑줄 태그
    var c = { tag: m ? m[1].toUpperCase() : '*', id: null, classes: [], attrs: [] };
    var rest = m ? s.slice(m[0].length) : s;
    var re = /([.#][\w\-]+)|(\[[^\]]+\])/g;
    var mm;
    while ((mm = re.exec(rest)) !== null) {
      var t = mm[0];
      if (t.charAt(0) === '.') c.classes.push(t.slice(1));
      else if (t.charAt(0) === '#') c.id = t.slice(1);
      else c.attrs.push(parseAttr(t.slice(1, -1)));
    }
    return c;
  }
  function parseAttr(body) {
    var m = body.match(/^([\w\-]+)\s*([*^$~|]?=)\s*(?:"([^"]*)"|'([^']*)'|([^\s\]]+))?\s*$/);
    if (!m) return { name: body.trim(), op: null, value: null };
    var val = m[3] !== undefined ? m[3] : (m[4] !== undefined ? m[4] : (m[5] !== undefined ? m[5] : null));
    return { name: m[1], op: m[2] || null, value: val };
  }
  function matches(node, c) {
    if (!node || node.nodeType !== 1) return false;
    if (c.tag !== '*' && node.tagName !== c.tag) return false;
    if (c.id && node.id !== c.id) return false;
    var cls = ' ' + String(node.className || '') + ' ';
    for (var i = 0; i < c.classes.length; i++) {
      if (cls.indexOf(' ' + c.classes[i] + ' ') < 0) return false;
    }
    for (var j = 0; j < c.attrs.length; j++) {
      var a = c.attrs[j];
      var v = node.attrs[a.name];
      if (v === undefined) return false;
      v = String(v);
      if (!a.op) continue;
      var want = a.value === null || a.value === undefined ? '' : String(a.value);
      if (a.op === '=' && v !== want) return false;
      if (a.op === '*=' && v.indexOf(want) < 0) return false;
      if (a.op === '^=' && v.indexOf(want) !== 0) return false;
      if (a.op === '$=' && v.slice(-want.length) !== want) return false;
      if (a.op === '~=' && (' ' + v + ' ').indexOf(' ' + want + ' ') < 0) return false;
      if (a.op === '|=' && !(v === want || v.indexOf(want + '-') === 0)) return false;
    }
    return true;
  }
  function chainOk(node, parts, idx) {
    if (!matches(node, parts[idx])) return false;
    if (idx === 0) return true;
    var p = node.parentElement;
    while (p) {
      if (chainOk(p, parts, idx - 1)) return true;
      p = p.parentElement;
    }
    return false;
  }
  function queryAll(root, sel) {
    var groups = String(sel).split(',');
    var all = [];
    (function walk(n) {
      for (var i = 0; i < n.childNodes.length; i++) {
        if (n.childNodes[i].nodeType === 1) {
          all.push(n.childNodes[i]);
          walk(n.childNodes[i]);
        }
      }
    })(root);
    var out = [];
    for (var gi = 0; gi < groups.length; gi++) {
      var g = groups[gi].replace(/^\s+|\s+$/g, '');
      if (!g) continue;
      var parts = g.split(/\s+/).map(parseCompound);
      for (var k = 0; k < all.length; k++) {
        if (chainOk(all[k], parts, parts.length - 1) && out.indexOf(all[k]) < 0) out.push(all[k]);
      }
    }
    return out;
  }

  var root = new Node(spec, null);
  var htmlEl = null;
  var bodyEl = null;
  for (var i = 0; i < root.childNodes.length; i++) {
    var c = root.childNodes[i];
    if (c.tagName === 'HTML') htmlEl = c;
  }
  if (!htmlEl) htmlEl = root;
  for (i = 0; i < htmlEl.childNodes.length; i++) {
    if (htmlEl.childNodes[i].tagName === 'BODY') bodyEl = htmlEl.childNodes[i];
  }
  if (!bodyEl) {
    bodyEl = new Node({ t: 'body' }, htmlEl);
    htmlEl.childNodes.push(bodyEl);
  }

  var document = {
    readyState: 'complete',
    title: TITLE,
    documentElement: htmlEl,
    body: bodyEl,
    querySelector: function (s) { return queryAll(htmlEl, s)[0] || null; },
    querySelectorAll: function (s) { return queryAll(htmlEl, s); }
  };

  function XHRMock() {
    this.status = 0;
    this.responseText = '';
    this._listeners = {};
  }
  XHRMock.prototype.addEventListener = function (name, fn) {
    (this._listeners[name] = this._listeners[name] || []).push(fn);
  };
  XHRMock.prototype.open = function (m, u) { this.__m = m; this.__u = u; };
  XHRMock.prototype.send = function () { this.__sent = true; };
  XHRMock.prototype.__reply = function (status, body) {
    this.status = status;
    this.responseText = body;
    var ls = this._listeners['loadend'] || [];
    for (var i = 0; i < ls.length; i++) ls[i].call(this, {});
  };

  var window = {
    document: document,
    innerHeight: 800,
    innerWidth: 400,
    getComputedStyle: function (el) {
      var st = String((el && el.attrs && el.attrs['style']) || '');
      var pm = st.match(/position\s*:\s*(fixed|sticky|absolute|relative|static)/);
      return {
        display: /display\s*:\s*none/.test(st) ? 'none' : 'block',
        visibility: /visibility\s*:\s*hidden/.test(st) ? 'hidden' : 'visible',
        opacity: /opacity\s*:\s*0(\.|;|$)/.test(st) ? '0' : '1',
        position: pm ? pm[1] : 'static'
      };
    },
    scrollBy: function (x, y) {
      globalThis.__scrolls.push({ x: x || 0, y: y || 0 });
      window.pageYOffset = (window.pageYOffset || 0) + (y || 0);
      if (typeof window.__onScroll === 'function') window.__onScroll(window.pageYOffset);
    },
    scrollTo: function (x, y) {
      globalThis.__scrolls.push({ x: x || 0, y: y || 0, to: true });
      window.pageYOffset = y || 0;
      if (typeof window.__onScroll === 'function') window.__onScroll(window.pageYOffset);
    },
    pageYOffset: 0,
    XMLHttpRequest: XHRMock,
    fetch: undefined
  };

  globalThis.document = document;
  globalThis.window = window;
  globalThis.location = { href: __URL__ };
  globalThis.__clicks = clicks;
  globalThis.__scrolls = [];
  globalThis.__events = [];
  globalThis.__submits = [];
  function MockEvent(type, opts) {
    this.type = type;
    this.bubbles = !!(opts && opts.bubbles);
    this.cancelable = !!(opts && opts.cancelable);
    this.key = (opts && opts.key) || '';
  }
  globalThis.Event = MockEvent;
  globalThis.MouseEvent = MockEvent;
  globalThis.KeyboardEvent = MockEvent;
  globalThis.HTMLInputElement = function () {};
  globalThis.HTMLTextAreaElement = function () {};
  globalThis.__mk = function (tag, attrs, text, parentSel) {
    var node = new Node({ t: tag, a: attrs || {}, c: [] }, null);
    if (text) node.childNodes.push({ nodeType: 3, _text: text, childNodes: [], textContent: text, innerText: text });
    var parent = parentSel ? document.querySelector(parentSel) : document.body;
    if (parent) parent.appendChild(node);
    return node;
  };
  globalThis.__setText = function (sel, text) {
    var el = document.querySelector(sel);
    if (!el) return false;
    el.childNodes = [{ nodeType: 3, _text: text, childNodes: [], textContent: text, innerText: text }];
    return true;
  };
  globalThis.__xhr = function (method, url, status, body) {
    var x = new window.XMLHttpRequest();
    x.open(method, url);
    x.send();
    x.__reply(status, body);
    return true;
  };
})()
