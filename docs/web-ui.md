# Workbench: the server's browser page

A Frostlake HTTP server can serve a page of its own: an object browser, SQL worksheets and the query history of
the account it plays. It is plain HTML, CSS and JavaScript inside the engine's jar - nothing to install or build -
and it reaches the server through the same HTTP API every driver uses ([http-api.md](http-api.md)).

## Turning it on

Off by default. In `frostlake.properties`:

```properties
http.ui.enabled=true
```

Then open `http://localhost:<port>/ui/`. With the property set the server

- serves the page's three files under `/ui/` (and nothing else from the jar), and
- answers the requests the page sends from the server's **own origin** - the scheme, host and port the page was
  loaded from. Every other origin is still refused unless `http.cors.allowedOrigins` lists it
  ([Browser pages (CORS)](http-api.md#browser-pages-cors)).

A server bound to the loopback interface (the default) is reached by a browser on the same machine only. To use
the page from another machine, bind the server to an address that machine reaches (`http.host`), turn on
`http.authentication=password`, and serve HTTPS (`http.tls.port`): the page then asks for a user and a password and
its sessions run as that user.

The page can also be opened apart from the server - from a file, or from another site - by adding
`?server=http://host:port` to its address; the server then has to list that page's origin in
`http.cors.allowedOrigins`.

## What it does

**Connect.** The page opens two sessions: one its worksheets run in, and one it browses with, so looking at the
object tree or the history never moves a worksheet's `LAST_QUERY_ID()` or its transaction. Both are released when
the page is closed or on *Sign out*. A session the server no longer holds (idle timeout, restart) is reported, with
a *Reconnect* that opens new ones.

**Context bar.** Role, warehouse, database and schema of the worksheet session, each a picker that runs the `USE`.
It follows what worksheets run (`USE`, `ALTER SESSION`, a procedure that moves the session).

**Objects.** Databases > schemas > tables, views, materialized views, dynamic tables, stages, file formats,
sequences, streams, tasks, pipes, functions and procedures, loaded level by level with `SHOW ... IN ...`; every
node reloads on its own, and the filter box narrows the names loaded so far. *Show dropped* lists dropped
databases, schemas and tables (`SHOW ... HISTORY`) with an *Undrop*. Opening an object shows

- what `SHOW` reports about it (owner, comment, times, row count),
- its columns (`DESCRIBE`) and its definition (`GET_DDL`),
- the first 100 rows of a table, view or stream,
- a stage's files (`LIST`), a stream's offset state, a pipe's status, and for a task *Resume*, *Suspend* and
  *Execute now*.

The arrow beside a name inserts it, fully qualified, into the worksheet.

**Worksheets.** Several, as tabs; kept in the browser's local storage, and renamed (double-click the tab),
duplicated, deleted, imported from and exported to `.sql` files.

| key | does |
|---|---|
| `Ctrl+Enter` | run the selection, or the statement the cursor is in |
| `Ctrl+Shift+Enter` | run the whole worksheet |
| `Ctrl+/` | comment or uncomment the selected lines |
| `Ctrl+F` | find |

Statements are sent one at a time, in order, and the first failure ends the run; a Snowflake Scripting block
(`DECLARE ... BEGIN ... END;`) is sent whole. *Cancel* cancels the statement that is running. Each statement gets
its own result tab with the row count, the time it took and its query id. A failure shows the server's message
with its code and SQLSTATE, and marks the place in the editor where the message names one.

**Result grid.** Column names and types, `NULL` shown as such, a sticky header, sorting by a column, a filter
over the rows fetched, copy of a cell (`Ctrl+C`), a row (click its number) or everything, and download as CSV or
JSON. A VARIANT, OBJECT or ARRAY cell opens formatted. The grid draws 500 rows at a time; the server sends the
whole result, so put a `LIMIT` on a query that answers more than a browser should hold.

**History.** The account's statements, newest first (`QUERY_HISTORY`): text, status, time, duration, rows, user,
role and warehouse, filtered by status, text, user, time range, or to the worksheet session alone. A statement
opens with its full text and error, and can be opened in a worksheet, run again, cancelled while it runs
(`SYSTEM$CANCEL_QUERY`), or asked for its result again (`RESULT_SCAN`) while the server still holds it. The
history is the server's in-memory record of its last 10,000 statements and starts empty after a restart.

**Server.** Version, account, region, time, sessions open and what `/api/health` reports.

## What it does not do yet

Autocompletion, a panel for session variables and bind values, administration views (users, roles, grants,
warehouses, parameters), a query plan graph, charts, and loading files from the browser.
