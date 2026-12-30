/* Frostlake Workbench: a page over the server's HTTP API. Plain JavaScript, no build step. */
(function () {
  'use strict';

  /** Each worksheet is stored under a key of its own, so that a window writes only the ones it changed. */
  var STORE = 'frostlake.workbench.sheet.';
  var ACTIVE = 'frostlake.workbench.active';
  var FORMER_STORE = 'frostlake.workbench.v1';
  var RENDER_STEP = 500;
  var el = function (id) { return document.getElementById(id); };

  function h(tag, attrs, kids) {
    var node = document.createElement(tag);
    if (attrs) {
      Object.keys(attrs).forEach(function (key) {
        var value = attrs[key];
        if (value === null || value === undefined || value === false) { return; }
        if (key === 'class') { node.className = value; }
        else if (key === 'text') { node.textContent = value; }
        else if (key.indexOf('on') === 0) { node.addEventListener(key.substring(2), value); }
        else { node.setAttribute(key, value === true ? '' : value); }
      });
    }
    (kids || []).forEach(function (kid) {
      if (kid === null || kid === undefined) { return; }
      node.appendChild(typeof kid === 'string' ? document.createTextNode(kid) : kid);
    });
    return node;
  }

  function toast(text) {
    var box = el('toast');
    box.textContent = text;
    box.hidden = false;
    clearTimeout(toast.timer);
    toast.timer = setTimeout(function () { box.hidden = true; }, 1800);
  }

  function copyText(text) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(function () { toast('Copied'); }, function () { toast('Copy failed'); });
      return;
    }
    var area = h('textarea', { class: 'offscreen' });
    area.value = text;
    document.body.appendChild(area);
    area.select();
    try { document.execCommand('copy'); toast('Copied'); } catch (e) { toast('Copy failed'); }
    area.remove();
  }

  /* ---------- identifiers and literals ---------- */

  /** The words that are no name without quotes. */
  var RESERVED = Object.create(null);
  ('ACCOUNT ALL ALTER AND ANY AS BETWEEN BY CASE CAST CHECK COLUMN CONNECT CONNECTION CONSTRAINT CREATE '
    + 'CROSS CURRENT CURRENT_DATE CURRENT_TIME CURRENT_TIMESTAMP CURRENT_USER DATABASE DEFAULT DELETE '
    + 'DISTINCT DROP ELSE EXISTS FALSE FOLLOWING FOR FROM FULL GRANT GROUP GSCLUSTER HAVING ILIKE IN '
    + 'INCREMENT INNER INSERT INTERSECT INTO IS ISSUE JOIN LATERAL LEFT LIKE LOCALTIME LOCALTIMESTAMP MINUS '
    + 'NATURAL NOT NULL OF ON OR ORDER ORGANIZATION QUALIFY REGEXP REVOKE RIGHT RLIKE ROW ROWS SAMPLE '
    + 'SCHEMA SELECT SET SOME START TABLE TABLESAMPLE THEN TO TRIGGER TRUE TRY_CAST UNION UNIQUE UPDATE '
    + 'USING VALUES VIEW WHEN WHENEVER WHERE WITH').split(' ')
    .forEach(function (word) { RESERVED[word] = true; });

  function quoteIdent(name) {
    return /^[A-Z_][A-Z0-9_$]*$/.test(name) && !RESERVED[name] ? name : '"' + String(name).replace(/"/g, '""') + '"';
  }
  function qualified(parts) { return parts.map(quoteIdent).join('.'); }
  function literal(text) { return "'" + String(text).replace(/\\/g, '\\\\').replace(/'/g, "''") + "'"; }

  /* ---------- JSON whose numbers keep their digits ---------- */

  /** Where the string that opens at a quote ends: the position after its closing quote. */
  function stringEnd(text, from) {
    var end = from + 1;
    for (;;) {
      end = text.indexOf('"', end);
      if (end < 0) { return text.length; }
      var back = end - 1;
      while (text[back] === '\\') { back--; }
      if ((end - back) % 2 === 1) { return end + 1; }
      end++;
    }
  }

  /**
   * Reads JSON as JSON.parse does, but for a number a JavaScript number does not print as it was written - more
   * digits than it holds, the zeros of 1.10 - which is read as its text.
   */
  function readJson(text) {
    var out = [];
    var kept = 0;
    var i = 0;
    while (i < text.length) {
      var code = text.charCodeAt(i);
      if (code === 34) {
        i = stringEnd(text, i);
      } else if (code === 45 || (code >= 48 && code <= 57)) {
        var end = i + 1;
        while (end < text.length && /[0-9.eE+-]/.test(text[end])) { end++; }
        var written = text.substring(i, end);
        if (String(Number(written)) !== written) {
          out.push(text.substring(kept, i), '"', written, '"');
          kept = end;
        }
        i = end;
      } else {
        i++;
      }
    }
    out.push(text.substring(kept));
    return JSON.parse(out.join(''));
  }

  /** An answer's body: exact in its NUMBER columns, while a FLOAT is the double it is. */
  function readAnswer(text) {
    var body = readJson(text);
    ((body && body.resultSets) || []).forEach(function (set) {
      (set.columns || []).forEach(function (column, at) {
        if (!FLOATING[column.dataType]) { return; }
        (set.rows || []).forEach(function (row) {
          if (typeof row[at] === 'string' && PLAIN_NUMBER.test(row[at])) { row[at] = Number(row[at]); }
        });
      });
    });
    return body;
  }

  var FLOATING = { FLOAT: 1, DOUBLE: 1, REAL: 1 };
  var PLAIN_NUMBER = /^-?\d+(\.\d+)?([eE][+-]?\d+)?$/;

  /** The order of two numbers, each a number or its text, by every digit. */
  function compareNumbers(a, b) {
    var x = Number(a);
    var y = Number(b);
    if (x !== x || y !== y) { return x !== x ? (y !== y ? 0 : 1) : -1; }
    if (x !== y) { return x < y ? -1 : 1; }
    var left = /^(-?)(\d+)(?:\.(\d+))?$/.exec(String(a));
    var right = /^(-?)(\d+)(?:\.(\d+))?$/.exec(String(b));
    if (!left || !right) { return 0; }
    var scale = Math.max((left[3] || '').length, (right[3] || '').length);
    var whole = [left, right].map(function (parts) {
      var digits = BigInt(parts[2] + (parts[3] || '').padEnd(scale, '0'));
      return parts[1] ? -digits : digits;
    });
    return whole[0] < whole[1] ? -1 : whole[0] > whole[1] ? 1 : 0;
  }

  /** Lays JSON text out over lines, every value as it is written; what is no object and no array stays as it is. */
  function pretty(value) {
    if (typeof value !== 'string') { return JSON.stringify(value, null, 2); }
    var parsed;
    try { parsed = JSON.parse(value); } catch (e) { return value; }
    if (parsed === null || typeof parsed !== 'object') { return value; }
    var out = '';
    var depth = 0;
    var i = 0;
    function line() { return '\n' + '  '.repeat(depth); }
    while (i < value.length) {
      var c = value[i];
      if (c === '"') {
        var end = stringEnd(value, i);
        out += value.substring(i, end);
        i = end;
        continue;
      }
      if (c === '{' || c === '[') {
        var next = i + 1;
        while (/\s/.test(value[next])) { next++; }
        if (value[next] === '}' || value[next] === ']') {
          out += c + value[next];
          i = next + 1;
          continue;
        }
        depth++;
        out += c + line();
      } else if (c === '}' || c === ']') {
        depth--;
        out += line() + c;
      } else if (c === ',') { out += c + line(); }
      else if (c === ':') { out += ': '; }
      else if (!/\s/.test(c)) { out += c; }
      i++;
    }
    return out;
  }

  /* ---------- the server ---------- */

  var conn = { base: '', auth: null, user: null, work: null, meta: null, workNumber: null, lost: false };

  function request(method, path, body) {
    var headers = {};
    if (body !== undefined) { headers['Content-Type'] = 'application/json'; }
    if (conn.auth) { headers.Authorization = conn.auth; }
    return fetch(conn.base + path, {
      method: method, credentials: 'omit', headers: headers, body: body === undefined ? undefined : JSON.stringify(body)
    }).then(function (answer) {
      return answer.text().then(function (text) {
        var parsed = null;
        try { parsed = text ? JSON.parse(text) : null; } catch (e) { parsed = null; }
        return { status: answer.status, body: parsed, text: text };
      });
    });
  }

  function openSession() {
    return request('POST', '/api/sessions', {}).then(function (answer) {
      if (answer.status === 401) { throw { signIn: true, message: 'Incorrect username or password was specified.' }; }
      if (!answer.body || !answer.body.success) {
        throw { message: (answer.body && (answer.body.errorMessage || answer.body.error)) || ('HTTP ' + answer.status) };
      }
      return answer.body.sessionId;
    });
  }

  /** Runs SQL in a session; resolves with the answer's body, or rejects with {lost} or {message}. */
  function run(session, sql, signal) {
    var headers = { 'Content-Type': 'application/json' };
    if (conn.auth) { headers.Authorization = conn.auth; }
    return fetch(conn.base + '/api/execute', {
      method: 'POST', credentials: 'omit', headers: headers, signal: signal,
      body: JSON.stringify({ sql: sql, sessionId: session, requireSession: true, multiStatementCount: 0 })
    }).then(function (answer) {
      return answer.text().then(function (text) {
        var body = null;
        try { body = readAnswer(text); } catch (e) { body = null; }
        if (answer.status === 404) { sessionLost(); throw { lost: true, message: 'The session is gone.' }; }
        if (!body) { throw { message: 'HTTP ' + answer.status + (text ? ': ' + text.substring(0, 300) : '') }; }
        if (body.error && body.success === undefined) { throw { message: body.error }; }
        return body;
      });
    });
  }

  /** Runs one statement in the browsing session and resolves with its rows as objects keyed by column name. */
  function ask(sql) {
    return run(conn.meta, sql).then(function (body) {
      if (!body.success) { throw { message: body.errorMessage || 'The statement failed.' }; }
      var set = body.resultSets && body.resultSets[body.resultSets.length - 1];
      return set ? rowsOf(set) : [];
    });
  }

  function rowsOf(set) {
    var names = set.columns.map(function (column) { return String(column.name).toLowerCase(); });
    return set.rows.map(function (row) {
      var item = {};
      names.forEach(function (name, i) { if (!(name in item)) { item[name] = row[i]; } });
      return item;
    });
  }

  function sessionLost() {
    if (conn.lost) { return; }
    conn.lost = true;
    el('conn-state').textContent = 'session lost';
    el('conn-state').className = 'pill bad';
    el('banner-text').textContent = 'The server no longer holds this session (idle timeout, restart, or the page was left). '
      + 'Session variables, temporary tables and an open transaction are gone.';
    el('banner').hidden = false;
  }

  function closeSessions() {
    [conn.work, conn.meta].forEach(function (id) {
      if (!id) { return; }
      var headers = conn.auth ? { Authorization: conn.auth } : {};
      try { fetch(conn.base + '/api/sessions/' + encodeURIComponent(id), { method: 'DELETE', headers: headers, credentials: 'omit',
        keepalive: true }); }
      catch (e) { /* the page is going away */ }
    });
    conn.work = null;
    conn.meta = null;
  }

  /* ---------- sign-in ---------- */

  /**
   * Whether the page asks which server it is for. A link may ask that it does, and never names the server itself: a
   * password would follow the link to whoever wrote it.
   */
  var hostedApart = location.protocol === 'file:' || new URLSearchParams(location.search).has('server');
  /** Set over the reload a sign-out ends in, so that the page does not connect by itself again. */
  var SIGNED_OUT = 'frostlake.workbench.signedout';

  function showSignIn(message, needsPassword) {
    el('app').hidden = true;
    el('signin').hidden = false;
    el('signin-url-row').hidden = !hostedApart;
    el('signin-note').textContent = needsPassword
      ? 'This server asks who a session is for.' : 'Connect to a Frostlake server.';
    el('signin-error').hidden = !message;
    el('signin-error').textContent = message || '';
    if (location.protocol === 'file:' && !el('signin-url').value) { el('signin-url').value = 'http://localhost:18082'; }
    (hostedApart && !el('signin-url').value ? el('signin-url') : el('signin-user')).focus();
  }

  function connect() {
    conn.lost = false;
    return openSession().then(function (work) {
      conn.work = work;
      return openSession();
    }).then(function (meta) {
      conn.meta = meta;
      return run(conn.work, 'SELECT TO_VARCHAR(CURRENT_SESSION()), CURRENT_USER()');
    }).then(function (body) {
      var row = body.success && body.resultSets[0] ? body.resultSets[0].rows[0] : [null, null];
      // Kept as text: a session's number is wider than a JavaScript number holds exactly.
      conn.workNumber = /^\d+$/.test(String(row[0])) ? String(row[0]) : null;
      conn.user = row[1];
      return run(conn.meta, 'SELECT TO_VARCHAR(CURRENT_SESSION())');
    }).then(function (body) {
      var own = body.success && body.resultSets[0] ? String(body.resultSets[0].rows[0][0]) : '';
      conn.metaNumber = /^\d+$/.test(own) ? own : null;
      el('signin').hidden = true;
      el('app').hidden = false;
      el('banner').hidden = true;
      el('conn-state').textContent = 'connected';
      el('conn-state').className = 'pill ok';
      el('conn-user').textContent = conn.user || '';
      return refreshContext(true);
    }).then(function () {
      loadDatabases();
      loadServer();
    });
  }

  el('signin-form').addEventListener('submit', function (event) {
    event.preventDefault();
    var user = el('signin-user').value.trim();
    var password = el('signin-password').value;
    if (hostedApart) { conn.base = el('signin-url').value.trim().replace(/\/+$/, ''); }
    conn.auth = user ? 'Basic ' + btoa(unescape(encodeURIComponent(user + ':' + password))) : null;
    connect().catch(function (failure) {
      showSignIn(failure.message || 'The server did not answer.', !!failure.signIn);
    });
  });

  el('signout').addEventListener('click', function () {
    closeSessions();
    conn.auth = null;
    el('signin-form').reset();
    // The page starts over: no result, object, history or answer still on its way stays for whoever comes next.
    try { sessionStorage.setItem(SIGNED_OUT, 'true'); } catch (e) { /* storage is off */ }
    location.reload();
  });
  el('banner-action').addEventListener('click', function () {
    conn.work = null;
    conn.meta = null;
    connect().catch(function (failure) { showSignIn(failure.message || 'The server did not answer.', !!failure.signIn); });
  });
  window.addEventListener('pagehide', closeSessions);
  // Brought back by the browser's Back button, the page is as it was left, and its sessions are closed.
  window.addEventListener('pageshow', function (event) {
    if (event.persisted && !el('app').hidden) { sessionLost(); }
  });

  /* ---------- context bar ---------- */

  var context = { role: null, warehouse: null, database: null, schema: null };

  function fillSelect(select, names, current, none) {
    select.textContent = '';
    if (none || !current) { select.appendChild(h('option', { value: '', text: none || '(none)' })); }
    var seen = false;
    names.forEach(function (name) {
      if (name === current) { seen = true; }
      select.appendChild(h('option', { value: name, text: name }));
    });
    if (current && !seen) { select.appendChild(h('option', { value: current, text: current })); }
    select.value = current || '';
  }

  /** Reads where the worksheet session stands; `whole` also reloads what the pickers offer. */
  function refreshContext(whole) {
    return standing().then(function (now) {
      var moved = whole || context.role !== now.role || context.database !== now.database;
      context = now;
      return moved ? alignBrowsing().then(loadPickers) : showContext();
    }).catch(function () { /* a lost session is reported by the next statement */ });
  }

  /** Where the worksheet session stands, asked of the server without a statement, which LAST_QUERY_ID() would name. */
  function standing() {
    return request('GET', '/api/sessions/' + encodeURIComponent(conn.work)).then(function (answer) {
      var body = answer.body;
      if (answer.status === 200 && body && body.namespace) {
        return { role: body.role, warehouse: body.warehouse, database: body.namespace.database,
          schema: body.namespace.schema };
      }
      if (answer.status !== 405) { throw { message: 'HTTP ' + answer.status }; }
      // A server of an earlier version tells it to a statement only.
      return run(conn.work, 'SELECT CURRENT_ROLE(), CURRENT_WAREHOUSE(), CURRENT_DATABASE(), CURRENT_SCHEMA()')
        .then(function (told) {
          var row = told.success && told.resultSets[0] ? told.resultSets[0].rows[0] : [null, null, null, null];
          return { role: row[0], warehouse: row[1], database: row[2], schema: row[3] };
        });
    });
  }

  /** The browsing session follows the worksheet session's role, so the tree shows what the worksheets reach. */
  function alignBrowsing() {
    if (!context.role) { return Promise.resolve(); }
    return run(conn.meta, 'USE ROLE ' + quoteIdent(context.role)).catch(function () { return null; });
  }

  var offered = { roles: [], warehouses: [], databases: [], schemas: [] };

  function names(sql) {
    return ask(sql).then(function (rows) {
      return rows.map(function (row) { return row.name; });
    }).catch(function () { return []; });
  }

  function loadPickers() {
    return Promise.all([
      names('SHOW ROLES'), names('SHOW WAREHOUSES'), names('SHOW DATABASES'),
      context.database ? names('SHOW SCHEMAS IN DATABASE ' + quoteIdent(context.database)) : Promise.resolve([])
    ]).then(function (lists) {
      offered.roles = lists[0]; offered.warehouses = lists[1]; offered.databases = lists[2]; offered.schemas = lists[3];
      showContext();
    });
  }

  function showContext() {
    // The session keeps a database its role does not see, or one dropped since; to a statement it has none.
    var seen = offered.databases.indexOf(context.database) >= 0;
    fillSelect(el('ctx-role'), offered.roles, context.role);
    fillSelect(el('ctx-warehouse'), offered.warehouses, context.warehouse);
    fillSelect(el('ctx-database'), offered.databases, seen ? context.database : null);
    fillSelect(el('ctx-schema'), offered.schemas, seen ? context.schema : null);
  }

  function pick(kind, select) {
    select.addEventListener('change', function () {
      if (!select.value) { showContext(); return; }
      var target = kind === 'SCHEMA' && context.database
        ? qualified([context.database, select.value]) : quoteIdent(select.value);
      run(conn.work, 'USE ' + kind + ' ' + target).then(function (body) {
        if (!body.success) { toast(body.errorMessage || 'USE failed'); }
        return refreshContext(kind === 'ROLE' || kind === 'DATABASE');
      }).catch(function (failure) { toast(failure.message); });
    });
  }
  pick('ROLE', el('ctx-role'));
  pick('WAREHOUSE', el('ctx-warehouse'));
  pick('DATABASE', el('ctx-database'));
  pick('SCHEMA', el('ctx-schema'));

  /* ---------- side tabs ---------- */

  Array.prototype.forEach.call(document.querySelectorAll('.side-tabs button'), function (button) {
    button.addEventListener('click', function () {
      Array.prototype.forEach.call(document.querySelectorAll('.side-tabs button'), function (other) {
        other.classList.toggle('on', other === button);
      });
      ['objects', 'history', 'server'].forEach(function (name) {
        el('side-' + name).hidden = name !== button.dataset.side;
      });
      if (button.dataset.side === 'history') { loadHistory(); }
      if (button.dataset.side === 'server') { loadServer(); }
    });
  });

  /* ---------- object tree ---------- */

  var KINDS = [
    { key: 'TABLE', label: 'Tables', show: 'TABLES', tag: 'T', ddl: 'TABLE', preview: true, drop: true },
    { key: 'VIEW', label: 'Views', show: 'VIEWS', tag: 'V', ddl: 'VIEW', preview: true },
    { key: 'MATERIALIZED VIEW', label: 'Materialized views', show: 'MATERIALIZED VIEWS', tag: 'MV', ddl: 'VIEW', preview: true },
    { key: 'DYNAMIC TABLE', label: 'Dynamic tables', show: 'DYNAMIC TABLES', tag: 'DT', ddl: 'DYNAMIC_TABLE', preview: true },
    { key: 'STAGE', label: 'Stages', show: 'STAGES', tag: 'ST' },
    { key: 'FILE FORMAT', label: 'File formats', show: 'FILE FORMATS', tag: 'FF', ddl: 'FILE_FORMAT' },
    { key: 'SEQUENCE', label: 'Sequences', show: 'SEQUENCES', tag: 'SQ', ddl: 'SEQUENCE' },
    { key: 'STREAM', label: 'Streams', show: 'STREAMS', tag: 'SM', ddl: 'STREAM', preview: true },
    { key: 'TASK', label: 'Tasks', show: 'TASKS', tag: 'TK', ddl: 'TASK' },
    { key: 'PIPE', label: 'Pipes', show: 'PIPES', tag: 'PI', ddl: 'PIPE' },
    { key: 'FUNCTION', label: 'Functions', show: 'USER FUNCTIONS', tag: 'FN', ddl: 'FUNCTION', routine: true },
    { key: 'PROCEDURE', label: 'Procedures', show: 'PROCEDURES', tag: 'PR', ddl: 'PROCEDURE', routine: true }
  ];
  var tree = el('tree');
  var showDropped = false;

  function treeNode(options) {
    var kids = h('div', { class: 'kids', hidden: true });
    var twist = h('span', { class: 'twist', text: options.load ? '▸' : '' });
    var acts = h('span', { class: 'acts' });
    var row = h('div', { class: 'row', title: options.title || options.name }, [
      twist,
      options.tag ? h('span', { class: 'kind', text: options.tag }) : null,
      h('span', { class: 'name' + (options.dropped ? ' dropped' : ''), text: options.name }),
      acts
    ]);
    var node = h('div', { class: 'node', role: 'treeitem' }, [row, kids]);
    node.dataset.name = String(options.name).toLowerCase();
    var loaded = false;
    function load(force) {
      if (!options.load || (loaded && !force)) { return; }
      loaded = true;
      kids.textContent = '';
      kids.appendChild(h('div', { class: 'note', text: 'Loading…' }));
      options.load().then(function (children) {
        kids.textContent = '';
        if (!children.length) { kids.appendChild(h('div', { class: 'note', text: 'None' })); }
        children.forEach(function (child) { kids.appendChild(child); });
        applyTreeFilter();
      }).catch(function (failure) {
        kids.textContent = '';
        kids.appendChild(h('div', { class: 'note error', text: failure.message || 'Could not load' }));
      });
    }
    function toggle(open) {
      kids.hidden = open === undefined ? !kids.hidden : !open;
      twist.textContent = options.load ? (kids.hidden ? '▸' : '▾') : '';
      if (!kids.hidden) { load(false); }
    }
    row.addEventListener('click', function () {
      if (options.open) {
        Array.prototype.forEach.call(tree.querySelectorAll('.row.sel'), function (other) { other.classList.remove('sel'); });
        row.classList.add('sel');
        options.open();
      }
      if (options.load) { toggle(); }
    });
    if (options.insert) {
      acts.appendChild(h('button', { type: 'button', title: 'Insert the name into the worksheet', text: '↵',
        onclick: function (event) { event.stopPropagation(); insertIntoSheet(options.insert); } }));
    }
    if (options.load) {
      acts.appendChild(h('button', { type: 'button', title: 'Reload', text: '↻',
        onclick: function (event) { event.stopPropagation(); kids.hidden = false; twist.textContent = '▾'; load(true); } }));
    }
    (options.actions || []).forEach(function (action) {
      acts.appendChild(h('button', { type: 'button', title: action.title, text: action.text,
        onclick: function (event) { event.stopPropagation(); action.run(); } }));
    });
    return node;
  }

  /** Counts the readings of the database list, so that a slow answer never replaces a later one. */
  var treeRequest = 0;

  function loadDatabases() {
    tree.textContent = '';
    tree.appendChild(h('div', { class: 'note', text: 'Loading…' }));
    var request = ++treeRequest;
    ask('SHOW DATABASES' + (showDropped ? ' HISTORY' : '')).then(function (rows) {
      if (request !== treeRequest) { return; }
      tree.textContent = '';
      rows.forEach(function (row) {
        var dropped = !!row.dropped_on;
        tree.appendChild(treeNode({
          name: row.name, tag: 'DB', dropped: dropped, insert: dropped ? null : quoteIdent(row.name),
          title: row.name + (row.comment ? ' — ' + row.comment : ''),
          load: dropped ? null : function () { return loadSchemas(row.name); },
          actions: dropped ? [{ title: 'UNDROP DATABASE', text: 'Undrop', run: function () {
            undrop('DATABASE', quoteIdent(row.name), loadDatabases);
          } }] : []
        }));
      });
      if (!rows.length) { tree.appendChild(h('div', { class: 'note', text: 'No databases' })); }
      applyTreeFilter();
    }).catch(function (failure) {
      if (request !== treeRequest) { return; }
      tree.textContent = '';
      tree.appendChild(h('div', { class: 'note error', text: failure.message || 'Could not load' }));
    });
  }

  function loadSchemas(database) {
    return ask('SHOW SCHEMAS' + (showDropped ? ' HISTORY' : '') + ' IN DATABASE ' + quoteIdent(database))
      .then(function (rows) {
        return rows.map(function (row) {
          var dropped = !!row.dropped_on;
          return treeNode({
            name: row.name, tag: 'SC', dropped: dropped, insert: dropped ? null : qualified([database, row.name]),
            load: dropped ? null : function () { return Promise.resolve(kindNodes(database, row.name)); },
            actions: dropped ? [{ title: 'UNDROP SCHEMA', text: 'Undrop', run: function () {
              undrop('SCHEMA', qualified([database, row.name]), loadDatabases);
            } }] : []
          });
        });
      });
  }

  function kindNodes(database, schema) {
    return KINDS.map(function (kind) {
      return treeNode({
        name: kind.label,
        load: function () { return loadObjects(database, schema, kind); }
      });
    });
  }

  function loadObjects(database, schema, kind) {
    var history = showDropped && kind.drop ? ' HISTORY' : '';
    return ask('SHOW ' + kind.show + history + ' IN SCHEMA ' + qualified([database, schema])).then(function (rows) {
      return rows.map(function (row) {
        var dropped = !!row.dropped_on;
        var signature = kind.routine ? signatureOf(row) : null;
        var path = qualified([database, schema, row.name]);
        var object = { kind: kind, database: database, schema: schema, name: row.name, path: path,
          signature: signature, row: row };
        return treeNode({
          name: kind.routine && signature ? row.name + signature : row.name, tag: kind.tag, dropped: dropped,
          insert: dropped ? null : path,
          open: dropped ? null : function () { openObject(object); },
          actions: dropped ? [{ title: 'UNDROP ' + kind.key, text: 'Undrop', run: function () {
            undrop(kind.key, path, loadDatabases);
          } }] : []
        });
      });
    });
  }

  /**
   * The argument types of a routine as a statement names it by them: SHOW lists "F(VECTOR(FLOAT, 3), DEFAULT NUMBER)
   * RETURN VARCHAR", which is the routine F(VECTOR(FLOAT, 3), NUMBER).
   */
  function signatureOf(row) {
    var listed = String(row.arguments || '');
    var open = listed.indexOf('(', listed.indexOf(row.name) === 0 ? row.name.length : 0);
    var depth = 0;
    for (var at = open; at >= 0 && at < listed.length; at++) {
      if (listed[at] === '(') { depth++; }
      else if (listed[at] === ')' && --depth === 0) {
        return listed.substring(open, at + 1).replace(/([(,]\s*)DEFAULT /g, '$1');
      }
    }
    return '()';
  }

  function undrop(kind, path, then) {
    // In the browsing session: a DDL statement would commit what the worksheets have open.
    run(conn.meta, 'UNDROP ' + kind + ' ' + path).then(function (body) {
      toast(body.success ? 'Restored ' + path : (body.errorMessage || 'UNDROP failed'));
      then();
    }).catch(function (failure) { toast(failure.message); });
  }

  /** Narrows the tree to the names that hold the text in the filter box, with all that is under one of them. */
  function applyTreeFilter() {
    var wanted = el('tree-filter').value.trim().toLowerCase();
    /** Shows a node where its name matches, or one above or below it does; answers whether one at or below it does. */
    function show(node, within) {
      var row = node.children[0];
      var kids = node.children[1];
      // A heading such as Tables is no object's name.
      var own = node.dataset.name.indexOf(wanted) >= 0 && row.querySelector('.kind') !== null;
      var below = false;
      Array.prototype.forEach.call(kids.children, function (child) {
        if (child.classList.contains('node') && show(child, within || own)) { below = true; }
      });
      node.hidden = !(own || below || within);
      if (below && wanted) {
        kids.hidden = false;
        row.querySelector('.twist').textContent = '▾';
      }
      return own || below;
    }
    Array.prototype.forEach.call(tree.children, function (node) {
      if (node.classList.contains('node')) { show(node, !wanted); }
    });
  }
  el('tree-filter').addEventListener('input', applyTreeFilter);
  el('tree-refresh').addEventListener('click', function () { loadDatabases(); loadPickers(); });
  el('tree-dropped').addEventListener('change', function () { showDropped = el('tree-dropped').checked; loadDatabases(); });

  /* ---------- tabs ---------- */

  var tabs = [];
  var active = null;
  /** The worksheet that runs: they share one session, which runs one statement at a time and is canceled whole. */
  var busy = null;

  function setBusy(tab) {
    busy = tab;
    tabs.forEach(function (other) { if (other.sheet) { other.ready(); } });
  }
  var strip = el('tab-strip');
  var panes = el('panes');

  function addTab(tab) {
    tab.button = h('div', { class: 'tab', role: 'tab', title: tab.title }, [
      tab.dot = h('span', { class: 'dot', hidden: true }),
      tab.label = h('span', { class: 'label', text: tab.title }),
      h('button', { type: 'button', class: 'x', title: 'Close', text: '×',
        onclick: function (event) { event.stopPropagation(); closeTab(tab); } })
    ]);
    tab.button.addEventListener('click', function () { showTab(tab); });
    if (tab.sheet) {
      tab.button.addEventListener('dblclick', function () { renameSheet(tab); });
    }
    strip.appendChild(tab.button);
    tab.pane.hidden = true;
    panes.appendChild(tab.pane);
    tabs.push(tab);
    if (tab.sheet) { tab.ready(); }
    showTab(tab);
    return tab;
  }

  function showTab(tab) {
    active = tab;
    tabs.forEach(function (other) {
      other.button.classList.toggle('on', other === tab);
      other.pane.hidden = other !== tab;
    });
    if (tab.shown) { tab.shown(); }
    noteActive();
  }

  function closeTab(tab) {
    if (busy === tab) { toast('The worksheet is running: cancel it first'); return; }
    if (tab.sheet && tab.sheet.text.trim() && !window.confirm('Delete the worksheet "' + tab.sheet.name + '"?')) { return; }
    if (tab.sheet) {
      clearTimeout(tab.saving);
      tab.saving = null;
      try { localStorage.removeItem(STORE + tab.sheet.id); } catch (e) { /* storage is off */ }
    }
    dropTab(tab);
  }

  function dropTab(tab) {
    var at = tabs.indexOf(tab);
    tabs.splice(at, 1);
    tab.button.remove();
    tab.pane.remove();
    if (!tabs.some(function (other) { return other.sheet; })) { newSheet(); }
    else if (active === tab) { showTab(tabs[Math.max(0, at - 1)]); }
  }

  /* ---------- worksheets: storage ---------- */

  /** Stores a worksheet as it stands; `soon` waits for a pause in the typing. */
  function saveSheet(tab, soon) {
    clearTimeout(tab.saving);
    tab.saving = null;
    if (soon) {
      tab.saving = setTimeout(function () { saveSheet(tab, false); }, 400);
      return;
    }
    try { localStorage.setItem(STORE + tab.sheet.id, JSON.stringify(tab.sheet)); return true; }
    catch (e) { return false; /* storage is full or off: the sheet lives for this visit */ }
  }

  /** Stores what a pause in the typing has not stored yet: the page is going away. */
  function savePending() {
    tabs.forEach(function (tab) { if (tab.saving) { saveSheet(tab, false); } });
  }
  window.addEventListener('pagehide', savePending);

  function readSheet(text) {
    try {
      var sheet = JSON.parse(text);
      return sheet && typeof sheet.id === 'string' && typeof sheet.text === 'string' ? sheet : null;
    } catch (e) { return null; }
  }

  /** The stored worksheets, oldest first, with the ones a former version kept together under one key. */
  function storedSheets() {
    var sheets = [];
    try {
      var former = localStorage.getItem(FORMER_STORE);
      if (former) {
        var moved = true;
        (JSON.parse(former).sheets || []).forEach(function (sheet, at) {
          sheet.made = at;
          if (localStorage.getItem(STORE + sheet.id) === null) { moved = saveSheet({ sheet: sheet }, false) && moved; }
        });
        if (moved) { localStorage.removeItem(FORMER_STORE); }
      }
    } catch (e) { /* unreadable: left where it is */ }
    try {
      for (var i = 0; i < localStorage.length; i++) {
        var key = localStorage.key(i);
        var sheet = key.indexOf(STORE) === 0 ? readSheet(localStorage.getItem(key)) : null;
        if (sheet) { sheets.push(sheet); }
      }
    } catch (e) { /* storage is off */ }
    return sheets.sort(function (a, b) { return (a.made || 0) - (b.made || 0); });
  }

  /** Which worksheet the window shows is the window's own. */
  function noteActive() {
    try { if (active && active.sheet) { sessionStorage.setItem(ACTIVE, active.sheet.id); } } catch (e) { /* off */ }
  }

  /** Another window stored or deleted a worksheet this one shows too. */
  window.addEventListener('storage', function (event) {
    if (!event.key || event.key.indexOf(STORE) !== 0) { return; }
    var id = event.key.substring(STORE.length);
    var tab = tabs.filter(function (other) { return other.sheet && other.sheet.id === id; })[0];
    // What is being typed here, or runs here, is not taken away: it is stored again by the next change.
    if (!tab || tab.saving || busy === tab) { return; }
    if (event.newValue === null) {
      if (tab !== active) { dropTab(tab); }
      return;
    }
    var sheet = readSheet(event.newValue);
    if (sheet) { tab.take(sheet); }
  });

  function newSheet(text, name) {
    var taken = tabs.filter(function (tab) { return tab.sheet; }).map(function (tab) { return tab.sheet.name; });
    var number = 1;
    while (!name && taken.indexOf('Worksheet ' + number) >= 0) { number++; }
    var tab = addTab(sheetTab({ id: 's' + Date.now() + Math.floor(Math.random() * 1000000), made: Date.now(),
      name: name || 'Worksheet ' + number, text: text || '' }));
    saveSheet(tab, false);
    return tab;
  }

  function renameSheet(tab) {
    var name = window.prompt('Worksheet name', tab.sheet.name);
    if (name && name.trim()) {
      tab.sheet.name = name.trim();
      tab.named();
      saveSheet(tab, false);
    }
  }

  function insertIntoSheet(text) {
    var tab = active && active.sheet ? active : tabs.filter(function (other) { return other.sheet; })[0];
    if (!tab) { tab = newSheet(); }
    showTab(tab);
    tab.insert(text);
  }

  el('tab-new').addEventListener('click', function () { newSheet(); });
  el('tab-import').addEventListener('click', function () { el('tab-import-file').click(); });
  el('tab-import-file').addEventListener('change', function () {
    var file = el('tab-import-file').files[0];
    if (!file) { return; }
    var reader = new FileReader();
    reader.onload = function () { newSheet(String(reader.result), file.name.replace(/\.(sql|txt)$/i, '')); };
    reader.readAsText(file);
    el('tab-import-file').value = '';
  });

  /* ---------- SQL text: colouring and statement bounds ---------- */

  var KEYWORDS = ('ADD ALL ALTER AND ANY AS ASC BEGIN BETWEEN BY CALL CASE CAST CHECK CLONE COLUMN COMMENT COMMIT '
    + 'CONNECT COPY CREATE CROSS CURRENT DATABASE DECLARE DEFAULT DELETE DESC DESCRIBE DISTINCT DO DROP ELSE ELSEIF '
    + 'END EXCEPT EXCEPTION EXECUTE EXISTS EXPLAIN FALSE FETCH FILE FIRST FOR FORMAT FROM FULL FUNCTION GRANT GROUP '
    + 'HAVING IF ILIKE IMMEDIATE IN INNER INSERT INTERSECT INTO IS JOIN LAST LATERAL LEFT LET LIKE LIMIT LIST LOOP '
    + 'MATCHED MERGE MINUS NATURAL NOT NULL NULLS OF OFFSET ON OR ORDER OUTER OVER OVERWRITE PARTITION PIPE PIVOT '
    + 'PROCEDURE QUALIFY RAISE RECURSIVE REPEAT REPLACE RESUME RETURN RETURNS REVOKE RIGHT ROLE ROLLBACK ROW ROWS '
    + 'SAMPLE SCHEMA SELECT SEQUENCE SESSION SET SHOW STAGE START STREAM SUSPEND TABLE TASK TEMP TEMPORARY THEN TO '
    + 'TOP TRANSACTION TRANSIENT TRUE TRUNCATE UNDROP UNION UNPIVOT UNSET UNTIL UPDATE USE USING VALUES VIEW '
    + 'WAREHOUSE WHEN WHERE WHILE WINDOW WITH WITHIN').split(' ');
  var KEYWORD_SET = {};
  KEYWORDS.forEach(function (word) { KEYWORD_SET[word] = true; });

  var LOCATION = /^(file|s3|azure|gcs|https?)$/i;

  /** Splits SQL text into tokens: {type, text, start}; types are ws, com, str, quoted, num, word, semi, sym. */
  function tokens(text) {
    var out = [];
    var i = 0;
    var n = text.length;
    function push(type, end) { out.push({ type: type, text: text.substring(i, end), start: i }); i = end; }
    while (i < n) {
      var c = text[i];
      var two = text.substr(i, 2);
      var end;
      if (/\s/.test(c)) {
        end = i + 1;
        while (end < n && /\s/.test(text[end])) { end++; }
        push('ws', end);
      } else if (two === '--' || two === '//') {
        end = text.indexOf('\n', i);
        push('com', end < 0 ? n : end);
      } else if (two === '/*') {
        end = text.indexOf('*/', i + 2);
        push('com', end < 0 ? n : end + 2);
      } else if (two === '$$') {
        end = text.indexOf('$$', i + 2);
        push('str', end < 0 ? n : end + 2);
      } else if (c === "'") {
        end = i + 1;
        while (end < n) {
          if (text[end] === '\\') { end += 2; continue; }
          if (text[end] === "'") { if (text[end + 1] === "'") { end += 2; continue; } end++; break; }
          end++;
        }
        push('str', Math.min(end, n));
      } else if (c === '"') {
        end = i + 1;
        while (end < n) {
          if (text[end] === '"') { if (text[end + 1] === '"') { end += 2; continue; } end++; break; }
          end++;
        }
        push('quoted', Math.min(end, n));
      } else if (/[0-9]/.test(c)) {
        end = i + 1;
        while (end < n && /[0-9a-zA-Z_.]/.test(text[end])) { end++; }
        push('num', end);
      } else if (/[A-Za-z_$]/.test(c)) {
        end = i + 1;
        while (end < n && /[A-Za-z0-9_$]/.test(text[end])) { end++; }
        // A location written without quotes, file:///tmp/a.csv, whose slashes start no comment.
        if (text.substr(end, 3) === '://' && LOCATION.test(text.substring(i, end))) {
          end += 3;
          while (end < n && /[^ \t\r\n',;)]/.test(text[end])) { end++; }
          push('str', end);
        } else { push('word', end); }
      } else if (c === ';') {
        push('semi', i + 1);
      } else {
        push('sym', i + 1);
      }
    }
    return out;
  }

  function escapeHtml(text) {
    return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }

  /** How many lines are painted above and below the ones in sight. */
  var LINES_AROUND = 40;

  function coloured(text, bad) { return colouredPart(tokens(text), 0, text.length, bad); }

  /** The part of a text from one position to another as coloured HTML, given the whole text's tokens. */
  function colouredPart(list, from, to, bad) {
    var html = '';
    var low = 0;
    var high = list.length;
    while (low < high) {
      var middle = (low + high) >> 1;
      if (list[middle].start + list[middle].text.length <= from) { low = middle + 1; } else { high = middle; }
    }
    for (var at = low; at < list.length && list[at].start < to; at++) {
      var token = list[at];
      var body = escapeHtml(token.text.substring(from - token.start, to - token.start));
      var cls = null;
      if (token.type === 'com') { cls = 'tk-com'; }
      else if (token.type === 'str') { cls = 'tk-str'; }
      else if (token.type === 'num') { cls = 'tk-num'; }
      else if (token.type === 'word') {
        if (KEYWORD_SET[token.text.toUpperCase()]) { cls = 'tk-kw'; }
        else if (list[at + 1] && list[at + 1].text === '(') { cls = 'tk-fn'; }
      }
      if (bad !== null && bad !== undefined && bad >= token.start && bad < token.start + token.text.length
          && token.type !== 'ws') {
        cls = (cls ? cls + ' ' : '') + 'tk-bad';
      }
      html += cls ? '<span class="' + cls + '">' + body + '</span>' : body;
    }
    return html + '\n';
  }

  function words(list) {
    var set = Object.create(null);
    list.split(' ').forEach(function (word) { set[word] = true; });
    return set;
  }

  /** The words a statement starts after, so that a BEGIN there opens a block. */
  var STATEMENT_BEFORE = words('BEGIN THEN ELSE DO LOOP REPEAT');
  /** What never follows a block's BEGIN: it is a transaction's, or a column or an alias of that name. */
  var NO_BLOCK_AFTER = words('TRANSACTION WORK NAME FROM ELSE WHEN THEN AND OR IS IN AS');
  /** The words an END closes a branch or a loop with, neither a block nor a CASE. */
  var CLOSED_BY_WORD = words('IF LOOP FOR WHILE REPEAT');
  /** What an END follows where it is a column or an alias of that name. */
  var NAME_AFTER = words('SELECT DISTINCT AS BY ON WHERE AND OR NOT');

  /**
   * Where each statement of a text begins and ends. A semicolon ends a statement outside quotes and comments; inside
   * a scripting block - DECLARE or BEGIN ... END, as a statement of its own or as the body a CREATE gives - it does
   * not. A block opens and closes where the server's own reader has it: BEGIN, CASE and END are names too.
   */
  function statements(text) {
    var list = tokens(text).filter(function (token) { return token.type !== 'ws' && token.type !== 'com'; });
    var out = [];
    var first = null;
    var opener = null;
    var open = [];
    var declaring = false;
    var parens = 0;
    var selected = false;
    function wordAt(at) {
      var token = list[at];
      if (!token || token.type !== 'word') { return null; }
      var before = list[at - 1];
      // After a dot or a colon every word is a name: t.end, v:end.
      return before && (before.text === '.' || before.text === ':') ? null : token.text.toUpperCase();
    }
    /** Whether the token before starts a statement's place: the text's own, a block's, or a CREATE's body. */
    function startsHere(at) {
      if (list[at] === first) { return true; }
      var before = wordAt(at - 1);
      if (open.length || declaring) {
        return list[at - 1].type === 'semi' || STATEMENT_BEFORE[before] === true || list[at - 1].text === '(';
      }
      return (before === 'AS' || before === 'THEN') && parens === 0 && !selected
        && (opener === 'CREATE' || opener === 'ALTER' || opener === 'WITH');
    }
    function opensBlock(at) {
      var next = list[at + 1];
      return next !== undefined && next.type !== 'semi' && (next.type !== 'sym' || next.text === '(')
        && NO_BLOCK_AFTER[wordAt(at + 1)] !== true && startsHere(at);
    }
    function closes(at) {
      var before = list[at - 1];
      if (open[open.length - 1] === 'CASE') { return NAME_AFTER[wordAt(at - 1)] !== true && before.text !== '('; }
      return (before.type !== 'sym' || before.text === ')') && NAME_AFTER[wordAt(at - 1)] !== true;
    }
    for (var i = 0; i < list.length; i++) {
      var token = list[i];
      var word = wordAt(i);
      if (first === null) {
        if (token.type === 'semi') { continue; }
        first = token;
        opener = word;
        open = [];
        declaring = false;
        parens = 0;
        selected = false;
      }
      if (token.text === '(') { parens++; }
      else if (token.text === ')') { parens--; }
      else if (word === 'SELECT' && parens === 0) { selected = true; }
      else if (word === 'DECLARE' && !open.length && startsHere(i)) { declaring = true; }
      else if (word === 'BEGIN' && opensBlock(i)) { open.push('BEGIN'); declaring = false; }
      else if (word === 'CASE' && (open.length || declaring)) { open.push('CASE'); }
      else if (word === 'END' && open.length && CLOSED_BY_WORD[wordAt(i + 1)] !== true && closes(i)) {
        if (open.pop() === 'CASE' && wordAt(i + 1) === 'CASE') { i++; }
      }
      if (token.type === 'semi' && !open.length && !declaring) {
        out.push({ start: first.start, end: token.start });
        first = null;
      }
    }
    if (first !== null) { out.push({ start: first.start, end: text.length }); }
    return out;
  }

  function statementAt(text, caret) {
    var list = statements(text);
    for (var i = 0; i < list.length; i++) {
      if (caret <= list[i].end + 1) { return list[i]; }
    }
    return list.length ? list[list.length - 1] : null;
  }

  /* ---------- result grid ---------- */

  var NUMERIC = { NUMBER: 1, DECIMAL: 1, FLOAT: 1, DOUBLE: 1, INTEGER: 1, BIGINT: 1, REAL: 1, FIXED: 1 };
  var DEEP = { VARIANT: 1, OBJECT: 1, ARRAY: 1, MAP: 1 };

  function typeText(column) {
    var type = column.dataType || '';
    if (column.precision !== undefined && column.scale !== undefined && NUMERIC[type]) {
      return type + '(' + column.precision + ',' + column.scale + ')';
    }
    if (column.length !== undefined) { return type + '(' + column.length + ')'; }
    return type;
  }

  function cellText(value) {
    if (value === null || value === undefined) { return 'NULL'; }
    if (typeof value === 'object') { return JSON.stringify(value); }
    return String(value);
  }

  function showCell(title, value) {
    el('cell-view-title').textContent = title;
    el('cell-view-body').textContent = pretty(value);
    el('cell-view').hidden = false;
  }
  el('cell-view-close').addEventListener('click', function () { el('cell-view').hidden = true; });
  el('cell-view-copy').addEventListener('click', function () { copyText(el('cell-view-body').textContent); });

  function csvOf(columns, rows) {
    // An empty text is quoted: nothing between two commas is a NULL.
    function field(value) {
      if (value === null || value === undefined) { return ''; }
      if (value === '') { return '""'; }
      var text = typeof value === 'object' ? JSON.stringify(value) : String(value);
      return /[",\r\n]/.test(text) ? '"' + text.replace(/"/g, '""') + '"' : text;
    }
    var lines = [columns.map(function (column) { return field(column.name); }).join(',')];
    rows.forEach(function (row) { lines.push(row.map(field).join(',')); });
    return lines.join('\r\n') + '\r\n';
  }

  /** The rows as a JSON array of objects: a number with its digits, and a name that comes again numbered. */
  function jsonOf(columns, rows) {
    var taken = Object.create(null);
    columns.forEach(function (column) { taken[column.name] = true; });
    var used = Object.create(null);
    var keys = columns.map(function (column) {
      var name = column.name;
      var number = 2;
      while (used[name] || (name !== column.name && taken[name])) { name = column.name + '_' + number++; }
      used[name] = true;
      return JSON.stringify(name);
    });
    return '[' + rows.map(function (row) {
      return '\n  {' + keys.map(function (key, at) {
        var value = row[at] === undefined ? null : row[at];
        var exact = NUMERIC[columns[at].dataType] && typeof value === 'string' && PLAIN_NUMBER.test(value);
        return '\n    ' + key + ': ' + (exact ? value : JSON.stringify(value));
      }).join(',') + '\n  }';
    }).join(',') + (rows.length ? '\n' : '') + ']\n';
  }

  function download(name, type, text) {
    var link = h('a', { href: URL.createObjectURL(new Blob([text], { type: type })), download: name });
    document.body.appendChild(link);
    link.click();
    setTimeout(function () { URL.revokeObjectURL(link.href); link.remove(); }, 500);
  }

  /** A grid over one result set, with sort, filter, copy and export over the rows fetched. */
  function grid(set, name) {
    var columns = set.columns || [];
    var all = set.rows || [];
    var order = { column: -1, down: false };
    var wanted = '';
    var shown = RENDER_STEP;
    var picked = null;
    var body = h('tbody');
    var count = h('span', { class: 'muted' });
    var more = h('button', { type: 'button', text: 'Show more rows', hidden: true, onclick: function () {
      shown += RENDER_STEP; draw();
    } });
    var head = h('tr', null, [h('th', { class: 'rn', text: '#' })].concat(columns.map(function (column, at) {
      var cell = h('th', { title: 'Sort by ' + column.name }, [column.name, h('small', { text: typeText(column) })]);
      cell.addEventListener('click', function () {
        order = { column: at, down: order.column === at ? !order.down : false };
        draw();
      });
      return cell;
    })));
    var table = h('table', { class: 'grid' }, [h('thead', null, [head]), body]);

    function rows() {
      var list = all;
      if (wanted) {
        list = list.filter(function (row) {
          return row.some(function (value) { return cellText(value).toLowerCase().indexOf(wanted) >= 0; });
        });
      }
      if (order.column >= 0) {
        var at = order.column;
        var numeric = !!NUMERIC[columns[at].dataType];
        list = list.slice().sort(function (a, b) {
          var x = a[at]; var y = b[at];
          if (x === null || x === undefined) { return y === null || y === undefined ? 0 : 1; }
          if (y === null || y === undefined) { return -1; }
          var result = numeric ? compareNumbers(x, y) : cellText(x).localeCompare(cellText(y));
          return order.down ? -result : result;
        });
      }
      return list;
    }

    function draw() {
      var list = rows();
      body.textContent = '';
      list.slice(0, shown).forEach(function (row, at) {
        var line = h('tr', null, [h('td', { class: 'rn', text: String(at + 1), title: 'Copy the row',
          onclick: function () { copyText(row.map(cellText).join('\t')); } })]);
        row.forEach(function (value, col) {
          var column = columns[col] || {};
          var isNull = value === null || value === undefined;
          var deep = !isNull && (DEEP[column.dataType] || typeof value === 'object');
          var cell = h('td', { class: (isNull ? 'null' : NUMERIC[column.dataType] ? 'num' : '') + (deep ? ' deep' : ''),
            text: cellText(value) });
          cell.addEventListener('click', function () {
            if (picked) { picked.classList.remove('sel'); }
            picked = cell;
            cell.classList.add('sel');
            cell.dataset.copy = isNull ? '' : cellText(value);
            if (deep) { showCell(column.name, value); }
          });
          cell.addEventListener('dblclick', function () { showCell(column.name, isNull ? 'NULL' : value); });
          line.appendChild(cell);
        });
        body.appendChild(line);
      });
      count.textContent = list.length === all.length
        ? all.length + (all.length === 1 ? ' row' : ' rows')
        : list.length + ' of ' + all.length + ' rows';
      more.hidden = list.length <= shown;
      more.textContent = 'Show more rows (' + Math.min(shown, list.length) + ' of ' + list.length + ' shown)';
    }

    var filter = h('input', { type: 'search', placeholder: 'Filter rows', spellcheck: 'false' });
    filter.addEventListener('input', function () { wanted = filter.value.trim().toLowerCase(); shown = RENDER_STEP; draw(); });
    var wrap = h('div', { class: 'grid-wrap', tabindex: '0' }, [table]);
    wrap.addEventListener('keydown', function (event) {
      if ((event.ctrlKey || event.metaKey) && event.key === 'c' && picked) {
        copyText(picked.dataset.copy || '');
        event.preventDefault();
      }
    });
    var tools = h('span', null, [
      filter, ' ',
      h('button', { type: 'button', class: 'quiet', text: 'Copy all', title: 'Copy the rows shown, tab-separated',
        onclick: function () {
          copyText([columns.map(function (column) { return column.name; }).join('\t')].concat(
            rows().map(function (row) { return row.map(cellText).join('\t'); })).join('\n'));
        } }), ' ',
      h('button', { type: 'button', class: 'quiet', text: 'CSV', onclick: function () {
        download((name || 'result') + '.csv', 'text/csv', csvOf(columns, rows()));
      } }), ' ',
      h('button', { type: 'button', class: 'quiet', text: 'JSON', onclick: function () {
        download((name || 'result') + '.json', 'application/json', jsonOf(columns, rows()));
      } })
    ]);
    draw();
    return { node: wrap, count: count, tools: tools, more: more };
  }

  /* ---------- worksheet tab ---------- */

  function sheetTab(sheet) {
    var area = h('textarea', { spellcheck: 'false', autocapitalize: 'off', autocomplete: 'off', wrap: 'off',
      'aria-label': 'SQL' });
    area.value = sheet.text;
    var paintLines = h('div');
    var paint = h('pre', { 'aria-hidden': 'true' }, [paintLines]);
    var gutterLines = h('div');
    var gutter = h('div', { class: 'gutter' }, [gutterLines]);
    var editor = h('div', { class: 'editor' }, [gutter, h('div', { class: 'code' }, [paint, area])]);
    var runButton = h('button', { type: 'button', class: 'primary', text: 'Run', title: 'Run the selection, or the statement at the cursor (Ctrl+Enter)' });
    var runAll = h('button', { type: 'button', text: 'Run all', title: 'Run every statement of the worksheet (Ctrl+Shift+Enter)' });
    var cancel = h('button', { type: 'button', class: 'danger', text: 'Cancel', disabled: true });
    var state = h('span', { class: 'muted' });
    var findBox = h('input', { type: 'search', placeholder: 'Find', spellcheck: 'false' });
    var findCount = h('span', { class: 'muted' });
    var findBar = h('div', { class: 'find', hidden: true }, [findBox,
      h('button', { type: 'button', class: 'quiet', text: 'Next', onclick: function () { find(1); } }),
      h('button', { type: 'button', class: 'quiet', text: 'Previous', onclick: function () { find(-1); } }),
      findCount,
      h('button', { type: 'button', class: 'quiet', text: '×', title: 'Close', onclick: function () { findBar.hidden = true; area.focus(); } })]);
    var resTabs = h('div', { class: 'res-tabs' });
    var resBody = h('div', { class: 'res-body' }, [h('div', { class: 'empty', text: 'Run a statement to see its result here.' })]);
    var results = h('div', { class: 'results' }, [resTabs, resBody]);
    var bar = h('div', { class: 'sheet-bar' }, [
      runButton, runAll, cancel, state, h('span', { class: 'spacer' }),
      h('kbd', { text: 'Ctrl+Enter' }), h('kbd', { text: 'Ctrl+/' }), h('kbd', { text: 'Ctrl+F' }),
      h('button', { type: 'button', class: 'quiet', text: 'Rename', onclick: function () { renameSheet(tab); } }),
      h('button', { type: 'button', class: 'quiet', text: 'Duplicate', onclick: function () {
        newSheet(area.value, sheet.name + ' copy');
      } }),
      h('button', { type: 'button', class: 'quiet', text: 'Export .sql', onclick: function () {
        download(sheet.name.replace(/[^\w.-]+/g, '_') + '.sql', 'text/plain', area.value);
      } })
    ]);
    var pane = h('div', { class: 'pane' }, [bar, editor, findBar, results]);
    var badAt = null;
    var running = null;

    /** The text's tokens and where its lines start, as of the last change; and the lines painted, from and to. */
    var painted = { tokens: [], starts: [0], from: 0, to: 0 };

    function repaint() {
      var text = area.value;
      var starts = [0];
      for (var at = text.indexOf('\n'); at >= 0; at = text.indexOf('\n', at + 1)) { starts.push(at + 1); }
      painted = { tokens: tokens(text), starts: starts, from: 0, to: 0 };
      gutter.style.minWidth = 'calc(' + String(starts.length).length + 'ch + 15px)';
      sync();
    }

    /** Paints the lines in sight and some around them, where they are not painted yet, and moves them into place. */
    function sync() {
      var height = parseFloat(getComputedStyle(area).lineHeight) || 19.5;
      var top = area.scrollTop || 0;
      var lines = painted.starts.length;
      var from = Math.min(Math.floor(top / height), lines - 1);
      var to = Math.min(from + Math.ceil((area.clientHeight || 0) / height) + 1, lines);
      if (from < painted.from || to > painted.to) {
        painted.from = Math.max(0, from - LINES_AROUND);
        painted.to = Math.min(lines, to + LINES_AROUND);
        var end = painted.to < lines ? painted.starts[painted.to] : area.value.length;
        paintLines.innerHTML = colouredPart(painted.tokens, painted.starts[painted.from], end, badAt);
        numberLines();
      }
      var down = painted.from * height - top;
      paintLines.style.transform = 'translate(' + -(area.scrollLeft || 0) + 'px, ' + down + 'px)';
      gutterLines.style.transform = 'translateY(' + down + 'px)';
    }

    function numberLines() {
      gutterLines.textContent = '';
      for (var line = painted.from; line < painted.to; line++) {
        var end = line + 1 < painted.starts.length ? painted.starts[line + 1] : Infinity;
        gutterLines.appendChild(h('div', { class: badAt !== null && badAt >= painted.starts[line] && badAt < end ? 'bad' : null,
          text: String(line + 1) }));
      }
    }
    if (window.ResizeObserver) { new ResizeObserver(function () { sync(); }).observe(area); }
    area.addEventListener('scroll', sync);
    area.addEventListener('input', function () {
      sheet.text = area.value;
      badAt = null;
      repaint();
      saveSheet(tab, true);
    });

    function replaceRange(start, end, text, selectStart, selectEnd) {
      area.focus();
      area.setSelectionRange(start, end);
      if (!document.execCommand || !document.execCommand('insertText', false, text)) {
        area.setRangeText(text, start, end, 'end');
        area.dispatchEvent(new Event('input'));
      }
      if (selectStart !== undefined) { area.setSelectionRange(selectStart, selectEnd); }
    }

    /** Moves the lines the selection touches one step right, or left as far as they are indented. */
    function shiftLines(left) {
      var value = area.value;
      var start = area.selectionStart;
      var end = area.selectionEnd;
      var from = value.lastIndexOf('\n', start - 1) + 1;
      var to = value.indexOf('\n', Math.max(end - 1, start));
      if (to < 0) { to = value.length; }
      var before = value.substring(from, to);
      var first = null;
      var after = before.split('\n').map(function (line) {
        var moved = left ? line.replace(/^( {1,2}|\t)/, '') : line ? '  ' + line : line;
        if (first === null) { first = moved.length - line.length; }
        return moved;
      }).join('\n');
      if (after === before) { return; }
      var caret = Math.max(from, start + first);
      replaceRange(from, to, after, caret, start === end ? caret : Math.max(caret, end + after.length - before.length));
    }

    function toggleComment() {
      var value = area.value;
      var from = value.lastIndexOf('\n', area.selectionStart - 1) + 1;
      var to = value.indexOf('\n', Math.max(area.selectionEnd - 1, from));
      if (to < 0) { to = value.length; }
      var lines = value.substring(from, to).split('\n');
      var allCommented = lines.every(function (line) { return !line.trim() || /^\s*--/.test(line); });
      var changed = lines.map(function (line) {
        if (!line.trim()) { return line; }
        return allCommented ? line.replace(/^(\s*)-- ?/, '$1') : '-- ' + line;
      }).join('\n');
      replaceRange(from, to, changed, from, from + changed.length);
    }

    function find(step) {
      var wanted = findBox.value;
      if (!wanted) { findCount.textContent = ''; return; }
      var hay = area.value.toLowerCase();
      var needle = wanted.toLowerCase();
      var total = hay.split(needle).length - 1;
      var at = step > 0 ? hay.indexOf(needle, area.selectionEnd) : hay.lastIndexOf(needle, area.selectionStart - 1);
      if (at < 0) { at = step > 0 ? hay.indexOf(needle) : hay.lastIndexOf(needle); }
      findCount.textContent = total + (total === 1 ? ' match' : ' matches');
      if (at >= 0) {
        area.focus();
        area.setSelectionRange(at, at + needle.length);
        var line = area.value.substring(0, at).split('\n').length;
        area.scrollTop = Math.max(0, (line - 3) * 19.5);
        findBox.focus();
      }
    }
    findBox.addEventListener('keydown', function (event) {
      if (event.key === 'Enter') { find(event.shiftKey ? -1 : 1); event.preventDefault(); }
      if (event.key === 'Escape') { findBar.hidden = true; area.focus(); }
    });

    area.addEventListener('keydown', function (event) {
      var mod = event.ctrlKey || event.metaKey;
      if (mod && event.key === 'Enter') { event.preventDefault(); execute(event.shiftKey); }
      else if (mod && event.key === '/') { event.preventDefault(); toggleComment(); }
      else if (mod && (event.key === 'f' || event.key === 'F')) {
        event.preventDefault();
        findBar.hidden = false;
        var chosen = area.value.substring(area.selectionStart, area.selectionEnd);
        if (chosen && chosen.indexOf('\n') < 0) { findBox.value = chosen; }
        findBox.focus();
        findBox.select();
      } else if (event.key === 'Tab' && !mod) {
        event.preventDefault();
        if (event.shiftKey || area.selectionStart !== area.selectionEnd) { shiftLines(event.shiftKey); }
        else { replaceRange(area.selectionStart, area.selectionEnd, '  '); }
      }
    });

    function execute(whole) {
      if (busy) {
        toast(busy === tab ? 'The worksheet is running' : '"' + busy.sheet.name + '" is still running');
        return;
      }
      var text = area.value;
      var from = 0;
      var sql;
      if (!whole && area.selectionStart !== area.selectionEnd) {
        from = area.selectionStart;
        sql = text.substring(area.selectionStart, area.selectionEnd);
      } else if (!whole) {
        var bounds = statementAt(text, area.selectionStart);
        if (!bounds) { return; }
        from = bounds.start;
        sql = text.substring(bounds.start, bounds.end);
        area.setSelectionRange(bounds.start, bounds.end);
      } else {
        sql = text;
      }
      if (!sql.trim()) { return; }
      var parts = statements(sql).map(function (part) {
        return { start: from + part.start, text: sql.substring(part.start, part.end) };
      }).filter(function (part) { return part.text.trim(); });
      if (!parts.length) { return; }
      badAt = null;
      repaint();
      running = { abort: new AbortController(), stopped: false };
      setBusy(tab);
      var began = Date.now();
      var views = [];
      var onServer = 0;
      var answered = 0;
      var asking = null;
      // Each statement is its own request, in order, and the first failure ends the run: a scripting block is
      // sent whole, and what ran before a failure keeps its result.
      function step(at) {
        if (at >= parts.length || running.stopped) { return Promise.resolve(); }
        var part = parts[at];
        asking = part;
        state.textContent = 'Running ' + (at + 1) + ' of ' + parts.length + '\u2026';
        var started = Date.now();
        return run(conn.work, part.text, running.abort.signal).then(function (body) {
          answered++;
          onServer += body.executionTimeMs || 0;
          (body.resultSets || []).forEach(function (set) {
            views.push({ title: 'Result ' + (views.length + 1), set: set, sql: part.text.trim(),
              elapsed: Date.now() - started });
          });
          if (!body.success) {
            var place = failurePlace(body.errorMessage, part);
            if (place !== null) { badAt = place; repaint(); }
            views.push({ title: 'Error', bad: true, sql: part.text.trim(), error: (body.errorMessage || 'The statement failed.')
              + (body.errorCode !== undefined && body.errorCode !== null ? '\n\ncode ' + body.errorCode : '')
              + (body.sqlState ? '   SQLSTATE ' + body.sqlState : '') });
            running.stopped = true;
            return null;
          }
          return step(at + 1);
        });
      }
      step(0).catch(function (failure) {
        // Where no answer came, what the statement did is not known; the ones after it were not sent.
        var message = failure.name === 'AbortError' ? 'The request was dropped before the server answered.'
          : failure instanceof TypeError ? 'The connection to the server was lost before it answered.' : failure.message;
        views.push({ title: 'Error', bad: true, unanswered: true, sql: asking.text.trim(),
          error: (message || 'The request failed.')
          + (failure.message && failure.message !== message ? '\n\n' + failure.message : '')
          + (failure.lost ? '' : '\n\nThe statement may have run.') });
      }).then(function () {
        showViews(views, Date.now() - began, onServer, parts.length, answered);
        running = null;
        setBusy(null);
        afterRun(sql);
      });
    }

    cancel.addEventListener('click', function () {
      if (!running) { return; }
      state.textContent = 'Canceling…';
      running.stopped = true;
      request('POST', '/api/sessions/' + encodeURIComponent(conn.work) + '/cancel', {}).catch(function () {
        if (running) { running.abort.abort(); }
      });
    });
    runButton.addEventListener('click', function () { execute(false); area.focus(); });
    runAll.addEventListener('click', function () { execute(true); area.focus(); });

    /** Where a failure's "line L at position P" points in the worksheet, when the statement that failed is known. */
    function failurePlace(message, part) {
      var found = /line (\d+) at position (\d+)/.exec(message || '');
      if (!found || !part) { return null; }
      var lines = part.text.split('\n');
      var line = Number(found[1]);
      if (line < 1 || line > lines.length) { return null; }
      var offset = 0;
      for (var i = 0; i < line - 1; i++) { offset += lines[i].length + 1; }
      return part.start + offset + Number(found[2]);
    }

    function showViews(views, elapsed, onServer, asked, answered) {
      tab.views = views;
      resTabs.textContent = '';
      resBody.textContent = '';
      var failed = views.some(function (view) { return view.bad; });
      var results = views.length - (failed ? 1 : 0);
      state.textContent = (failed ? 'Failed' : answered < asked ? 'Canceled' : 'Done') + ' \u2014 '
        + (results === 1 ? '1 result' : results + ' results') + (asked > 1 ? ' of ' + asked + ' statements' : '') + ', '
        + onServer + ' ms on the server, ' + elapsed + ' ms in all';
      if (!views.length) {
        resBody.appendChild(h('div', { class: 'empty', text: 'The statement answered nothing.' }));
        return;
      }
      views.forEach(function (view, at) {
        view.button = h('button', { type: 'button', class: view.bad ? 'bad' : null, text: view.title,
          onclick: function () { pickView(view); } });
        resTabs.appendChild(view.button);
        view.index = at;
      });
      function pickView(view) {
        views.forEach(function (other) { other.button.classList.toggle('on', other === view); });
        resBody.textContent = '';
        if (view.sql) { resBody.appendChild(h('div', { class: 'res-sql', title: view.sql, text: view.sql.replace(/\s+/g, ' ') })); }
        if (view.error) {
          resBody.appendChild(h('div', { class: 'res-error', text: view.error }));
          return;
        }
        if (!view.grid) { view.grid = grid(view.set, sheet.name.replace(/[^\w.-]+/g, '_') + '-' + (view.index + 1)); }
        var took = h('span', { class: 'muted', text: view.elapsed + ' ms' });
        var queryId = h('span', { class: 'muted', text: view.queryId ? 'query ' + view.queryId : '' });
        view.idNode = queryId;
        resBody.appendChild(h('div', { class: 'res-head' }, [view.grid.count,
          view.set.updateCount !== undefined && view.set.updateCount >= 0
            ? h('span', { class: 'pill', text: view.set.updateCount + ' affected' }) : null,
          took, queryId, h('span', { class: 'spacer' }), view.grid.tools]));
        resBody.appendChild(view.grid.node);
        resBody.appendChild(view.grid.more);
      }
      pickView(views[views.length - 1].bad ? views[views.length - 1] : views[0]);
    }

    /** After a run: the statements have query ids the history knows, and the session may stand elsewhere. */
    function afterRun(sql) {
      if (conn.lost) { return; }
      var views = (tab.views || []).filter(function (view) { return !view.bad; });
      var unanswered = (tab.views || []).some(function (view) { return view.unanswered; });
      var ids = !views.length || unanswered || conn.workNumber === null ? Promise.resolve() : ask(
        'SELECT QUERY_ID FROM TABLE(SNOWFLAKE.INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION(SESSION_ID => '
        + conn.workNumber + ', RESULT_LIMIT => ' + Math.min(1000, (tab.views || []).length + 5) + '))').then(function (rows) {
        // Newest first; a failed statement has a row too, and no result.
        var skip = (tab.views || []).length - views.length;
        var listed = rows.slice(skip, skip + views.length).reverse();
        if (listed.length !== views.length) { return; }
        views.forEach(function (view, at) {
          view.queryId = listed[at].query_id;
          if (view.idNode) { view.idNode.textContent = 'query ' + view.queryId; }
        });
      }).catch(function () { /* the ids are a nicety */ });
      ids.then(function () {
        if (/\b(use|alter\s+session|call|execute)\b/i.test(sql)
            || /\b(create|drop|undrop)\s+(or\s+replace\s+)?(database|schema)\b/i.test(sql)) {
          refreshContext(/\b(create|drop|undrop|use\s+role)\b/i.test(sql));
        }
      });
    }

    var tab = { title: sheet.name, sheet: sheet, pane: pane,
      shown: function () { repaint(); area.focus(); },
      insert: function (text) { replaceRange(area.selectionStart, area.selectionEnd, text); },
      runText: function (sql) {
        area.value = sql;
        sheet.text = sql;
        saveSheet(tab, false);
        repaint();
        execute(true);
      },
      named: function () { tab.label.textContent = sheet.name; tab.button.title = sheet.name; },
      /** Shows the worksheet as another window stored it. */
      take: function (other) {
        sheet.name = other.name;
        tab.named();
        if (sheet.text !== other.text) {
          sheet.text = other.text;
          area.value = other.text;
          badAt = null;
          repaint();
        }
      },
      ready: function () {
        var free = busy === null;
        runButton.disabled = !free;
        runAll.disabled = !free;
        cancel.disabled = busy !== tab;
        tab.dot.hidden = busy !== tab;
      } };
    repaint();
    return tab;
  }

  /* ---------- object detail ---------- */

  function section(title, kids) {
    return h('section', null, [h('h3', { text: title })].concat(kids));
  }

  function loadInto(box, promise, render) {
    box.textContent = '';
    box.appendChild(h('div', { class: 'empty', text: 'Loading…' }));
    promise.then(function (value) {
      box.textContent = '';
      render(value);
    }).catch(function (failure) {
      box.textContent = '';
      box.appendChild(h('div', { class: 'res-error', text: failure.message || 'Could not load' }));
    });
  }

  function setOf(sql) {
    return run(conn.meta, sql).then(function (body) {
      if (!body.success) { throw { message: body.errorMessage }; }
      return body.resultSets[body.resultSets.length - 1];
    });
  }

  function gridBox(sql, name) {
    var box = h('div', { class: 'box' });
    var head = h('div', { class: 'res-head' });
    loadInto(box, setOf(sql), function (set) {
      var view = grid(set, name);
      head.textContent = '';
      head.appendChild(view.count);
      head.appendChild(h('span', { class: 'spacer' }));
      head.appendChild(view.tools);
      box.appendChild(view.node);
      box.appendChild(view.more);
    });
    return [head, box];
  }

  function openObject(object) {
    var existing = tabs.filter(function (tab) { return tab.objectPath === object.kind.key + ' ' + object.path + (object.signature || ''); })[0];
    if (existing) { showTab(existing); return; }
    var kind = object.kind;
    var named = object.path + (kind.routine ? object.signature : '');
    var detail = h('div', { class: 'detail' });
    var pane = h('div', { class: 'pane' }, [detail]);
    var acts = h('div', { class: 'acts' }, [
      h('button', { type: 'button', text: 'Insert name', onclick: function () { insertIntoSheet(object.path); } }),
      h('button', { type: 'button', text: 'Copy name', onclick: function () { copyText(object.path); } })
    ]);
    if (kind.preview) {
      acts.appendChild(h('button', { type: 'button', text: 'Query in worksheet', onclick: function () {
        newSheet('SELECT *\nFROM ' + object.path + '\nLIMIT 100;', object.name);
      } }));
    }
    acts.appendChild(h('button', { type: 'button', class: 'quiet', text: 'Reload', onclick: function () { refresh(); } }));

    /** Runs a statement in the browsing session: a DDL statement would commit what the worksheets have open. */
    function act(sql) {
      return function () {
        run(conn.meta, sql).then(function (body) {
          toast(body.success ? 'Done' : (body.errorMessage || 'Failed'));
          refresh();
        }).catch(function (failure) { toast(failure.message); });
      };
    }

    /** Reads the object's properties again, then shows it: the list it was opened from may be long out of date. */
    var reading = 0;
    function refresh() {
      var request = ++reading;
      // LIKE narrows what is listed; which row is the object's is judged by its whole name.
      var like = object.name.indexOf('\\') < 0 ? ' LIKE ' + literal(object.name) : '';
      ask('SHOW ' + kind.show + like + ' IN SCHEMA ' + qualified([object.database, object.schema])).then(function (rows) {
        if (request !== reading) { return; }
        var row = rows.filter(function (other) {
          return other.name === object.name && (!kind.routine || signatureOf(other) === object.signature);
        })[0];
        if (!row) { throw { message: object.path + ' is no longer there, or the role does not see it.' }; }
        object.row = row;
        fill();
      }).catch(function (failure) {
        if (request !== reading) { return; }
        detail.textContent = '';
        detail.appendChild(h('h2', { text: kind.key + '  ' + named }));
        detail.appendChild(acts);
        detail.appendChild(h('div', { class: 'res-error', text: failure.message || 'Could not load' }));
      });
    }

    function fill() {
      detail.textContent = '';
      detail.appendChild(h('h2', { text: kind.key + '  ' + named }));
      detail.appendChild(acts);
      var props = h('dl', { class: 'props' });
      Object.keys(object.row).forEach(function (key) {
        var value = object.row[key];
        if (value === null || value === undefined || value === '' || key === 'text') { return; }
        props.appendChild(h('dt', { text: key }));
        props.appendChild(h('dd', { text: cellText(value) }));
      });
      detail.appendChild(section('Properties', [props]));
      if (kind.key === 'TASK') {
        detail.appendChild(section('Run', [h('div', { class: 'acts' }, [
          h('button', { type: 'button', text: 'Resume', onclick: act('ALTER TASK ' + object.path + ' RESUME') }),
          h('button', { type: 'button', text: 'Suspend', onclick: act('ALTER TASK ' + object.path + ' SUSPEND') }),
          h('button', { type: 'button', text: 'Execute now', onclick: act('EXECUTE TASK ' + object.path) })
        ])]));
      }
      if (kind.key === 'STAGE') {
        detail.appendChild(section('Files', gridBox('LIST @' + object.path, object.name + '-files')));
      } else if (kind.key === 'PIPE') {
        var status = h('pre', { class: 'ddl' });
        loadInto(status, setOf('SELECT SYSTEM$PIPE_STATUS(' + literal(object.path) + ')'), function (set) {
          status.textContent = pretty(set.rows[0] ? set.rows[0][0] : '');
        });
        detail.appendChild(section('Status', [status]));
      } else if (kind.key === 'STREAM') {
        var has = h('div', { class: 'muted' });
        loadInto(has, setOf('SELECT SYSTEM$STREAM_HAS_DATA(' + literal(object.path) + ')'), function (set) {
          has.textContent = 'Has data: ' + cellText(set.rows[0] ? set.rows[0][0] : null)
            + (object.row.stale !== undefined ? '   stale: ' + cellText(object.row.stale) : '')
            + (object.row.stale_after ? '   stale after: ' + cellText(object.row.stale_after) : '');
        });
        detail.appendChild(section('Offset', [has]));
      }
      if (!kind.routine && kind.key !== 'STAGE' && kind.key !== 'PIPE' && kind.key !== 'TASK'
          && kind.key !== 'SEQUENCE' && kind.key !== 'FILE FORMAT') {
        detail.appendChild(section('Columns', gridBox('DESCRIBE ' + (kind.key === 'STREAM' ? 'STREAM ' : kind.key === 'TABLE' || kind.key === 'DYNAMIC TABLE' ? 'TABLE ' : 'VIEW ') + object.path, object.name + '-columns')));
      }
      if (kind.ddl) {
        var ddl = h('pre', { class: 'ddl' });
        loadInto(ddl, setOf('SELECT GET_DDL(' + literal(kind.ddl) + ', ' + literal(named) + ')'), function (set) {
          var text = set.rows[0] ? String(set.rows[0][0]) : '';
          ddl.innerHTML = coloured(text, null);
          ddl.parentNode.insertBefore(h('div', { class: 'acts' }, [
            h('button', { type: 'button', class: 'quiet', text: 'Copy definition', onclick: function () { copyText(text); } }),
            h('button', { type: 'button', class: 'quiet', text: 'Open in worksheet', onclick: function () { newSheet(text, object.name + ' DDL'); } })
          ]), ddl);
        });
        detail.appendChild(section('Definition', [ddl]));
      }
      if (kind.preview) {
        detail.appendChild(section('Preview (first 100 rows)', gridBox('SELECT * FROM ' + object.path + ' LIMIT 100', object.name)));
      }
    }
    fill();
    var tab = addTab({ title: object.name, pane: pane });
    tab.objectPath = kind.key + ' ' + object.path + (object.signature || '');
  }

  /* ---------- history ---------- */

  /** Counts the searches, so that a slow answer never replaces a later one's. */
  var historyRequest = 0;

  function loadHistory() {
    var request = ++historyRequest;
    var list = el('hist-list');
    var mine = el('hist-scope').value === 'mine' && conn.workNumber !== null;
    var source = mine
      ? 'SNOWFLAKE.INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION(SESSION_ID => ' + conn.workNumber + ', RESULT_LIMIT => 10000)'
      : 'SNOWFLAKE.INFORMATION_SCHEMA.QUERY_HISTORY(RESULT_LIMIT => 10000)';
    var where = [];
    if (el('hist-status').value === 'SUCCESS') { where.push("EXECUTION_STATUS = 'SUCCESS'"); }
    else if (el('hist-status').value === 'FAILED') { where.push("EXECUTION_STATUS NOT IN ('SUCCESS', 'RUNNING', 'QUEUED')"); }
    else if (el('hist-status').value === 'RUNNING') { where.push("EXECUTION_STATUS IN ('RUNNING', 'QUEUED')"); }
    if (el('hist-text').value.trim()) { where.push('QUERY_TEXT ILIKE ' + literal('%' + el('hist-text').value.trim().replace(/[%_]/g, '\\$&') + '%') + " ESCAPE '\\\\'"); }
    if (el('hist-user').value.trim()) { where.push('USER_NAME ILIKE ' + literal(el('hist-user').value.trim() + '%')); }
    if (el('hist-range').value) { where.push('START_TIME >= DATEADD(MINUTE, -' + Number(el('hist-range').value) + ', CURRENT_TIMESTAMP())'); }
    // What the page itself asks while browsing is left out.
    if (!mine && conn.metaNumber) { where.push('SESSION_ID <> ' + conn.metaNumber); }
    list.textContent = '';
    list.appendChild(h('div', { class: 'note muted', text: 'Loading…' }));
    ask('SELECT QUERY_ID, QUERY_TEXT, EXECUTION_STATUS, ERROR_CODE, ERROR_MESSAGE, USER_NAME, ROLE_NAME, '
      + 'WAREHOUSE_NAME, TO_VARCHAR(SESSION_ID) AS SESSION_ID, TO_VARCHAR(START_TIME) AS START_TIME, '
      + 'TOTAL_ELAPSED_TIME, ROWS_PRODUCED FROM TABLE(' + source + ')'
      + (where.length ? ' WHERE ' + where.join(' AND ') : '') + ' ORDER BY START_TIME DESC LIMIT 200').then(function (rows) {
      if (request !== historyRequest) { return; }
      list.textContent = '';
      if (!rows.length) { list.appendChild(h('div', { class: 'note muted', text: 'Nothing matches.' })); }
      rows.forEach(function (row) {
        var ok = row.execution_status === 'SUCCESS';
        var live = row.execution_status === 'RUNNING' || row.execution_status === 'QUEUED';
        list.appendChild(h('div', { class: 'hist', title: row.query_text, onclick: function () { openHistory(row); } }, [
          h('div', { class: 'sql', text: String(row.query_text || '').replace(/\s+/g, ' ') }),
          h('div', { class: 'meta' }, [
            h('span', { class: ok || live ? null : 'bad', text: row.execution_status }),
            h('span', { text: String(row.start_time || '').substring(0, 19) }),
            h('span', { text: live || row.total_elapsed_time === null || row.total_elapsed_time < 0
              ? 'running' : row.total_elapsed_time + ' ms' }),
            row.rows_produced === null || row.rows_produced === undefined ? null : h('span', { text: row.rows_produced + ' rows' }),
            h('span', { text: [row.user_name, row.role_name, row.warehouse_name].filter(Boolean).join(' / ') })
          ])
        ]));
      });
    }).catch(function (failure) {
      if (request !== historyRequest) { return; }
      list.textContent = '';
      list.appendChild(h('div', { class: 'note error', text: failure.message || 'Could not load' }));
    });
  }
  ['hist-status', 'hist-scope', 'hist-range'].forEach(function (id) { el(id).addEventListener('change', loadHistory); });
  ['hist-text', 'hist-user'].forEach(function (id) {
    el(id).addEventListener('keydown', function (event) { if (event.key === 'Enter') { loadHistory(); } });
  });
  el('hist-refresh').addEventListener('click', loadHistory);

  function openHistory(row) {
    var detail = h('div', { class: 'detail' });
    var live = row.execution_status === 'RUNNING' || row.execution_status === 'QUEUED';
    var result = h('div');
    var props = h('dl', { class: 'props' });
    [['Query id', row.query_id], ['Status', row.execution_status], ['Started', row.start_time],
      ['Elapsed', live || row.total_elapsed_time === null || row.total_elapsed_time < 0
        ? null : row.total_elapsed_time + ' ms'], ['Rows', row.rows_produced],
      ['User', row.user_name], ['Role', row.role_name], ['Warehouse', row.warehouse_name], ['Session', row.session_id],
      ['Error code', row.error_code]].forEach(function (pair) {
      if (pair[1] === null || pair[1] === undefined || pair[1] === '') { return; }
      props.appendChild(h('dt', { text: pair[0] }));
      props.appendChild(h('dd', { text: String(pair[1]) }));
    });
    var text = h('pre', { class: 'ddl' });
    text.innerHTML = coloured(String(row.query_text || ''), null);
    detail.appendChild(h('h2', { text: 'Query ' + row.query_id }));
    detail.appendChild(h('div', { class: 'acts' }, [
      h('button', { type: 'button', text: 'Open in worksheet', onclick: function () { newSheet(String(row.query_text || ''), 'From history'); } }),
      h('button', { type: 'button', text: 'Run again', onclick: function () { newSheet('', 'Re-run').runText(String(row.query_text || '')); } }),
      h('button', { type: 'button', text: 'Copy text', onclick: function () { copyText(String(row.query_text || '')); } }),
      h('button', { type: 'button', text: 'Copy id', onclick: function () { copyText(String(row.query_id)); } }),
      live ? h('button', { type: 'button', class: 'danger', text: 'Cancel', onclick: function () {
        ask('SELECT SYSTEM$CANCEL_QUERY(' + literal(row.query_id) + ')').then(function (rows) {
          toast(rows[0] ? cellText(rows[0][Object.keys(rows[0])[0]]) : 'Cancel sent');
        }).catch(function (failure) { toast(failure.message); });
      } }) : null,
      !live && row.execution_status === 'SUCCESS' ? h('button', { type: 'button', text: 'Show its result', onclick: function () {
        result.textContent = '';
        gridBox('SELECT * FROM TABLE(RESULT_SCAN(' + literal(row.query_id) + '))', 'query-' + row.query_id)
          .forEach(function (node) { result.appendChild(node); });
      } }) : null
    ]));
    detail.appendChild(section('Details', [props]));
    if (row.error_message) { detail.appendChild(h('div', { class: 'res-error', text: row.error_message })); }
    detail.appendChild(section('Statement', [text]));
    detail.appendChild(result);
    addTab({ title: 'Query ' + String(row.query_id).substring(0, 8), pane: h('div', { class: 'pane' }, [detail]) });
  }

  /* ---------- server ---------- */

  function loadServer() {
    var box = el('server-info');
    Promise.all([
      request('GET', '/api/health').catch(function () { return { body: null }; }),
      ask('SELECT CURRENT_VERSION(), CURRENT_ACCOUNT(), CURRENT_REGION(), CURRENT_TIMESTAMP()').catch(function () { return []; })
    ]).then(function (parts) {
      var health = parts[0].body || {};
      var row = parts[1][0] || {};
      var keys = Object.keys(row);
      var list = h('dl');
      [['Server', conn.base || location.origin], ['Status', health.status || 'unknown'],
        ['Sessions open', health.activeSessions], ['Version', row[keys[0]]], ['Account', row[keys[1]]],
        ['Region', row[keys[2]]], ['Server time', row[keys[3]]], ['Signed in as', conn.user],
        ['Worksheet session', conn.workNumber]].forEach(function (pair) {
        if (pair[1] === null || pair[1] === undefined) { return; }
        list.appendChild(h('dt', { text: pair[0] }));
        list.appendChild(h('dd', { text: String(pair[1]) }));
      });
      box.textContent = '';
      box.appendChild(list);
    });
  }
  el('server-refresh').addEventListener('click', loadServer);

  /* ---------- start ---------- */

  var stored = storedSheets();
  var shownLast = null;
  try { shownLast = sessionStorage.getItem(ACTIVE); } catch (e) { /* storage is off */ }
  stored.forEach(function (sheet) { addTab(sheetTab(sheet)); });
  if (!stored.length) { newSheet('SELECT CURRENT_VERSION();'); }
  var wanted = tabs.filter(function (tab) { return tab.sheet && tab.sheet.id === shownLast; })[0];
  if (wanted) { showTab(wanted); }

  window.frostlakeWorkbench = { statements: statements, tokens: tokens, csvOf: csvOf, jsonOf: jsonOf, pretty: pretty,
    readAnswer: readAnswer, compareNumbers: compareNumbers };

  var signedOut = false;
  try {
    signedOut = sessionStorage.getItem(SIGNED_OUT) !== null;
    sessionStorage.removeItem(SIGNED_OUT);
  } catch (e) { /* storage is off */ }

  if (hostedApart || signedOut) {
    showSignIn('', false);
  } else {
    connect().catch(function (failure) {
      showSignIn(failure.signIn ? '' : failure.message, !!failure.signIn);
    });
  }
}());
