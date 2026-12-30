/*
 * A browser window as far as the Workbench's script needs one: elements read from the page's own HTML, events,
 * timers that run when they are told to, storage shared between windows, and requests that go to the server when
 * the test sends them on. `host` is the test's side; `page` is what the test drives the window with.
 */
var window = globalThis;
var page = {};

(function () {
  'use strict';

  var VOID = { meta: 1, link: 1, input: 1 };
  var FLAGS = { hidden: 1, disabled: 1 };

  function Text(text) { this.data = text; this.parentNode = null; }
  Object.defineProperty(Text.prototype, 'textContent', { get: function () { return this.data; } });

  function Element(tag) {
    this.tagName = tag.toUpperCase();
    this.childNodes = [];
    this.parentNode = null;
    this.attributes = {};
    this.dataset = {};
    this.listeners = {};
    this.className = '';
    this.hidden = false;
    this.disabled = false;
    this.text = '';
    this.selectionStart = 0;
    this.selectionEnd = 0;
    this.files = [];
    this.style = {};
    var self = this;
    this.classList = {
      list: function () { return self.className.split(/\s+/).filter(Boolean); },
      contains: function (name) { return this.list().indexOf(name) >= 0; },
      add: function (name) { if (!this.contains(name)) { self.className = this.list().concat(name).join(' '); } },
      remove: function (name) { self.className = this.list().filter(function (n) { return n !== name; }).join(' '); },
      toggle: function (name, on) { if (on) { this.add(name); } else { this.remove(name); } }
    };
  }
  Element.prototype = {
    get children() { return this.childNodes.filter(function (kid) { return kid instanceof Element; }); },
    get textContent() { return this.childNodes.map(function (kid) { return kid.textContent; }).join(''); },
    set textContent(text) {
      this.childNodes.forEach(function (kid) { kid.parentNode = null; });
      this.childNodes = [];
      if (text !== '') { this.appendChild(new Text(String(text))); }
    },
    set innerHTML(html) {
      this.textContent = '';
      parse(html).childNodes.slice().forEach(function (kid) { this.appendChild(kid); }, this);
    },
    get value() { return this.text; },
    set value(text) { this.text = String(text); this.selectionStart = this.selectionEnd = this.text.length; },
    setAttribute: function (name, value) {
      if (FLAGS[name]) { this[name] = true; } else if (name === 'class') { this.className = value; }
      else if (name === 'value') { this.text = value; } else if (name.indexOf('data-') === 0) { this.dataset[name.substring(5)] = value; }
      this.attributes[name] = value;
      if (name === 'title') { this.title = value; }
    },
    appendChild: function (kid) { return this.insertBefore(kid, null); },
    insertBefore: function (kid, before) {
      if (kid.parentNode) { kid.remove(); }
      kid.parentNode = this;
      var at = before ? this.childNodes.indexOf(before) : this.childNodes.length;
      this.childNodes.splice(at, 0, kid);
      return kid;
    },
    remove: function () {
      if (!this.parentNode) { return; }
      this.parentNode.childNodes.splice(this.parentNode.childNodes.indexOf(this), 1);
      this.parentNode = null;
    },
    addEventListener: function (type, listener) { (this.listeners[type] = this.listeners[type] || []).push(listener); },
    dispatchEvent: function (event) {
      event.stopped = false;
      event.stopPropagation = function () { event.stopped = true; };
      event.preventDefault = function () { event.prevented = true; };
      for (var at = this; at && !event.stopped; at = at.parentNode) {
        (at.listeners[event.type] || []).slice().forEach(function (listener) { listener.call(at, event); });
      }
      return !event.prevented;
    },
    click: function () { if (!this.disabled) { this.dispatchEvent(new Event('click')); } },
    focus: function () { document.activeElement = this; },
    reset: function () { this.querySelectorAll('input').forEach(function (input) { input.text = ''; }); },
    select: function () { this.setSelectionRange(0, this.text.length); },
    setSelectionRange: function (start, end) { this.selectionStart = start; this.selectionEnd = end; },
    setRangeText: function (text, start, end) {
      this.text = this.text.substring(0, start) + text + this.text.substring(end);
      this.selectionStart = this.selectionEnd = start + text.length;
    },
    all: function () {
      var out = [];
      this.children.forEach(function (kid) { out.push(kid); out.push.apply(out, kid.all()); });
      return out;
    },
    is: function (step) {
      var classes = step.split('.');
      var tag = classes.shift();
      var self = this;
      return (!tag || this.tagName === tag.toUpperCase())
        && classes.every(function (name) { return self.classList.contains(name); });
    },
    /** The selectors the page uses: tags and classes, descendants, and `:scope >` before the first of them. */
    querySelectorAll: function (selector) {
      var steps = selector.split(' ');
      var from = [this];
      while (steps.length) {
        var step = steps.shift();
        var next = [];
        if (step === ':scope') {
          steps.shift();
          step = steps.shift();
          next = this.children.filter(function (kid) { return kid.is(step); });
        } else {
          from.forEach(function (node) {
            node.all().forEach(function (kid) { if (kid.is(step) && next.indexOf(kid) < 0) { next.push(kid); } });
          });
        }
        from = next;
      }
      return from;
    },
    querySelector: function (selector) { return this.querySelectorAll(selector)[0] || null; }
  };

  Text.prototype.remove = Element.prototype.remove;

  window.Event = function (type) { this.type = type; };

  function parse(html) {
    var root = new Element('document');
    var at = root;
    html.replace(/<!--[\s\S]*?-->|<!DOCTYPE[^>]*>/g, '').replace(/<\/(\w+)>|<(\w+)([^>]*)>|([^<]+)/g,
      function (whole, close, open, attributes, text) {
        if (close) { at = at.parentNode; }
        else if (open) {
          var node = at.appendChild(new Element(open));
          attributes.replace(/([\w-]+)(?:="([^"]*)")?/g, function (one, name, value) {
            node.setAttribute(name, value === undefined ? '' : value);
          });
          if (!VOID[open]) { at = node; }
        } else { at.appendChild(new Text(text.replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&'))); }
        return '';
      });
    return root;
  }

  var root = parse(host.html());
  window.document = {
    body: root.querySelector('body'),
    activeElement: null,
    createElement: function (tag) { return new Element(tag); },
    createTextNode: function (text) { return new Text(text); },
    getElementById: function (id) {
      return root.all().filter(function (node) { return node.attributes.id === id; })[0] || null;
    },
    querySelectorAll: function (selector) { return root.querySelectorAll(selector); }
  };

  var frame = new Element('window');
  window.addEventListener = function (type, listener) { frame.addEventListener(type, listener); };
  page.reloaded = false;
  window.location = { protocol: 'http:', search: host.search(), origin: host.origin(),
    reload: function () { page.reloaded = true; } };
  /** What the page is styled as: the tests give the editor a height of its own. */
  window.getComputedStyle = function () { return { lineHeight: '20px' }; };
  window.URLSearchParams = function (search) {
    this.has = function (name) { return search.substring(1).split('&').some(function (part) {
      return part.split('=')[0] === name;
    }); };
  };
  window.navigator = {};
  window.confirm = function () { return true; };
  window.AbortController = function () { this.signal = {}; this.abort = function () { return undefined; }; };
  window.Blob = function (parts) { this.text = parts.join(''); };
  window.URL = { createObjectURL: function (blob) { page.downloaded = blob.text; return 'blob:'; },
    revokeObjectURL: function () { return undefined; } };

  function storage(shared) {
    return {
      getItem: function (key) { return host.stored(shared, key); },
      setItem: function (key, value) { host.store(shared, key, String(value)); },
      removeItem: function (key) { host.store(shared, key, null); },
      key: function (at) { return host.storedKey(shared, at); },
      get length() { return host.storedCount(shared); }
    };
  }
  window.localStorage = storage(true);
  window.sessionStorage = storage(false);

  var timers = [];
  window.setTimeout = function (run, after) { timers.push({ run: run, after: after || 0 }); return timers[timers.length - 1]; };
  window.clearTimeout = function (timer) { timers = timers.filter(function (other) { return other !== timer; }); };

  var requests = [];
  window.fetch = function (url, options) {
    return new Promise(function (resolve, reject) {
      page.credentials = (options || {}).credentials;
      requests.push({ url: url, options: options || {}, resolve: resolve, reject: reject });
    });
  };

  /* ---------- what the test does ---------- */

  /** Statements holding one of these texts are lost on their way, or wait. */
  page.lost = null;
  page.held = null;

  /** Sends the next request that does not wait; answers whether there was one. */
  page.step = function () {
    for (var i = 0; i < requests.length; i++) {
      var body = requests[i].options.body || '';
      if (page.held !== null && body.indexOf(page.held) >= 0) { continue; }
      var request = requests.splice(i, 1)[0];
      if (page.lost !== null && body.indexOf(page.lost) >= 0) {
        request.reject(new TypeError('Failed to fetch'));
        return true;
      }
      var answer = host.send(request.options.method || 'GET', request.url, request.options.body || null);
      var status = answer.status();
      var text = answer.body();
      request.resolve({ status: status, text: function () { return Promise.resolve(text); } });
      return true;
    }
    return false;
  };
  page.runTimers = function () { var due = timers; timers = []; due.forEach(function (timer) { timer.run(); }); };
  page.fire = function (type, key, value) {
    var event = new Event(type);
    event.persisted = key === 'persisted';
    event.key = key;
    event.newValue = value;
    frame.dispatchEvent(event);
  };

  page.pane = function () {
    return document.getElementById('panes').children.filter(function (pane) { return !pane.hidden; })[0];
  };
  page.area = function () { return page.pane().querySelector('textarea'); };
  page.button = function (text) {
    return page.pane().querySelectorAll('button').filter(function (button) { return button.textContent === text; })[0];
  };
  page.type = function (sql) { page.area().value = sql; page.area().dispatchEvent(new Event('input')); };
  page.runAll = function (sql) { page.type(sql); page.button('Run all').click(); };
  page.tab = function (name) {
    return document.querySelectorAll('.tab').filter(function (tab) {
      return tab.querySelector('.label').textContent === name;
    })[0];
  };
  page.tabNames = function () {
    return document.querySelectorAll('.tab .label').map(function (label) { return label.textContent; }).join(', ');
  };
  page.state = function () { return page.pane().querySelector('.sheet-bar .muted').textContent; };
  page.results = function () {
    return page.pane().querySelectorAll('.res-tabs button').map(function (button) { return button.textContent; }).join(', ');
  };
  page.shown = function () { return page.pane().querySelector('.res-body').textContent; };
  page.rows = function () {
    return page.pane().querySelectorAll('.grid tbody tr').map(function (row) {
      return row.children.slice(1).map(function (cell) { return cell.textContent; }).join('|');
    }).join(' ;; ');
  };
  page.open = function (name) {
    document.getElementById('tree').querySelectorAll('.row').filter(function (row) {
      return row.querySelector('.name').textContent === name;
    })[0].click();
  };
}());
