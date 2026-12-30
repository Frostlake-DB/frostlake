# HTTP API

`dev.frostlake.http.DatabaseHttpServer` (`data/start-http-server.sh [PORT] [--data dir] [-f init.sql]`,
default port 18082) serves the engine as JSON over HTTP. With `--data <dir>` its data outlives it - see
[persistence.md](persistence.md); without, it ends with the server. `DatabaseHttpServer <port> <file>` reads its
configuration from a named properties file, and does not start where that file cannot be read. Every Frostlake driver speaks this protocol, and so does the
JDBC driver's `jdbc:frostlake://host:port/db` transport. Nothing is authenticated — see [scope.md](scope.md).

The same server also answers Snowflake's REST APIs for resource management under `/api/v2` — see
[rest-api.md](rest-api.md) — and the endpoints the Snowflake JDBC driver itself talks to, so that driver
connects unchanged — see [The Snowflake JDBC driver](#the-snowflake-jdbc-driver). Snowpipe Streaming clients write
rows through the REST API of its high-performance architecture under `/v2/streaming` — see
[snowpipe-streaming.md](snowpipe-streaming.md).

## `POST /api/execute`

Request:

```json
{"sql": "SELECT 1", "sessionId": "…", "requireSession": true, "autoCommit": true}
```

| field | meaning |
|---|---|
| `sql` | one statement, or several separated by semicolons |
| `sessionId` | optional: the session to run in (see *Sessions*) |
| `requireSession` | optional, default `true`: a `sessionId` naming no live session is refused (404) and nothing runs. `false` starts a fresh session under that id instead (see *Sessions*) |
| `multiStatementCount` | optional: how many statements this request holds. The account's driver sends the count with the statement, and the server refuses a request whose statement count differs. `0` means any number. A request that omits the field inherits the session's `MULTI_STATEMENT_COUNT`, which starts at 1. |
| `readOnly` | optional: `true` asks for the request to run only if it changes nothing. Every statement of it must then be a query, a `SHOW`, a `DESCRIBE` or an `EXPLAIN`, and none may reach a write another way; otherwise the request is refused and nothing runs (see *Read-only requests*). A session opened read-only answers for a request that omits the field |
| `queryTimeout` | optional: the client's query timeout in seconds. A statement still running when it is up is canceled, `SQL execution canceled`, as a cancel cancels it (see *Canceling a statement*). `0`, or a field left out, sets none; the session's `STATEMENT_TIMEOUT_IN_SECONDS` bounds every statement either way. |
| `autoCommit` | optional: the client's autocommit mode. The session's `AUTOCOMMIT` setting follows it whenever it changes — the first value a session receives, and each later value that differs from the one before it — and the statement then runs under it, as it would after `ALTER SESSION SET AUTOCOMMIT`. A request that omits the field, or repeats the value it last sent, leaves the setting as it stands, so an `ALTER SESSION SET AUTOCOMMIT` run in between stays in force. |

Response:

```json
{"success": true, "sessionId": "…", "newSession": false, "errorMessage": null,
 "executionTimeMs": 3, "resultSets": [ … ]}
```

| status | when |
|---|---|
| 200 | the statement ran — or FAILED: `success` says which. A failed statement carries `errorMessage` and the `sessionId` it ran in; the session and its context survive the failure. |
| 400 | the body has no `sql` field: nothing ran, and the answer is the usual failure — `success: false`, `errorMessage: "SQL is required"`, `sessionId: null` |
| 404 | `sessionId` names no live session and the request did not set `requireSession: false`: nothing ran, and `sessionId` is null |
| 405 | any method but POST |
| 413 | the body is larger than `http.maxRequestBytes` (see [What a request is held to](#what-a-request-is-held-to)): nothing ran |
| 500 | the server could not handle the request at all (an unreadable body, an internal fault such as a class it cannot load). A fault is always answered, never left to the client's timeout. |

Decide success from the body's `success`: a SQL error is an answer, not a transport failure.

Every answer to a request that ran in a session — a failed statement's included — carries `namespace`, where the
session stands once the request has run and as whom: `{"database": "TEST_DB", "schema": "PUBLIC", "user": "…"}`,
each name as the catalog holds it, the database or schema null when the session has none, and the user as
`CURRENT_USER()` names it. A `USE`, a `CREATE SCHEMA` or a procedure may have moved the session; the account reports
where its session stands with every statement, and a driver's `getCatalog`, `getSchema` and `getUserName` answer
with it. A session created with `POST /api/sessions` reports it too. An answer that concerns no session's statement
leaves it out.

A failed statement's answer carries `sqlState` and `errorCode` where the account's are known, and leaves them out
otherwise: the pair the account's driver reports for the failure's family — `42S02` with `2003` for a missing table,
`02000` with `2003` for a missing schema, `42000` with `1003` for a syntax error, `22012` with `100051` for a
division by zero, `P0001` with the declared code for an exception a script raised — and a canceled statement's
`57014`, with `604` for a cancel or a query timeout and with `630` for the session's `STATEMENT_TIMEOUT_IN_SECONDS`
(`Statement reached its statement or warehouse timeout of 1 second(s) and was canceled.`).

A `sql` that holds no statement — empty, blank, a lone `;` or only comments — is a statement like any other and
fails as the account fails it: 200 with `success: false` and `SQL compilation error:` / `Empty SQL statement.`, in a session.

Several statements in one request are **refused unless the caller asks for them**, as the account refuses them:
`Actual statement count 2 did not match the desired statement count 1.` Ask with `multiStatementCount` on the
request, or with `ALTER SESSION SET MULTI_STATEMENT_COUNT = n` for the session; `0` allows any number. The count
is matched in both directions, so declaring 2 and sending 1 is refused too. A request refused for its count is
listed in QUERY_HISTORY as a failed query. What the account does not count does
not count here either: a trailing `;`, an empty statement, a `;` inside a string, a quoted identifier, a comment
or a `$$…$$` body, and a scripting block counts as one statement. The text is compiled before it is
counted, as the account compiles it: a text that will not parse is refused with its syntax error whatever its
count, in whichever statement the fault lies, while a fault found only when a statement runs leaves the count
refusal to answer. **The count is the parser's own** — the statements the text runs as — so a text cannot count
as one statement and run as two: `SELECT 1 AS a$$b; DELETE FROM t` is two (the `$$` is part of a name), and so
is a statement after a line comment that a carriage return ends.

The text of an `EXECUTE IMMEDIATE` is counted the same way, before any of it runs: against the request's
`multiStatementCount` when the request sends one, else against the session's `MULTI_STATEMENT_COUNT` — and
always against the session's inside a scripting block. When a text of several statements runs, a request that
is that `EXECUTE IMMEDIATE` alone answers one `resultSets` entry per statement of the text, in order; the same
`EXECUTE IMMEDIATE` as one statement of a request of several answers a single row, `multiple statement
execution` = `Multiple statements executed successfully.`, in its place. An `EXECUTE IMMEDIATE FROM` a staged file is
not counted, and answers with its last statement's result alone.

When one statement of such a request fails, the answer **names the statement that failed**, as the account names
it: its own text — the first thirty characters of it, followed by `...`, when it is longer — the line it starts
on, and its column within that line — counted from zero — with the statement's own error carried inside.

```
JavaScript execution error: Uncaught Execution of multiple statements failed on statement
"SELECT * FROM nowhere" (at line 1, position 52).
SQL compilation error:
Object 'NOWHERE' does not exist or not authorized. in SYSTEM$MULTISTMT at …
```

What the statements before the failing one changed **stays**: each statement of an `EXECUTE IMMEDIATE` text of
several is a statement of its own and commits at its own end — even inside a transaction the caller has open,
whose `ROLLBACK` undoes only what the caller changed around the text; a transaction the text opens itself is the
text's to end. The places inside the text are the text's own: as it is written when the request hands the text
over itself (`EXECUTE IMMEDIATE $$/* c */ SELECT nosuch$$` is refused at position 15), and with a comment that
opens it not counted when a scripting block runs it — a statement of its own there, placed as a request is
(position 7). The sentence that names a failing statement follows the same rule, and quotes the statement
without a comment that closes it.

There are **no partial result sets**: `resultSets` is empty however far the script got, which is what the account
answers too — a client cannot read the results of the statements that did run. A statement sent on its own fails
with its own error and nothing around it, and a script whose text will not parse is refused as a whole before any
of it runs, with an ordinary syntax error naming no statement.

### Result sets

```json
{"columns": [{"name": "I", "dataType": "NUMBER", "precision": 38, "scale": 0, "nullable": true},
             {"name": "S", "dataType": "VARCHAR", "nullable": true, "length": 9},
             {"name": "T", "dataType": "TIMESTAMP_NTZ", "precision": 0, "scale": 3, "nullable": true}],
 "rows": [[1, "a", "2024-01-01 00:00:00.000"], [2, "b", null]], "rowCount": 2, "updateCount": -1,
 "jdbcUpdateCount": -1}
```

`precision` and `scale` describe a fixed-point NUMBER. One fixed-point column is named `DECIMAL` instead: the
size a file transfer answers — a GET's `size`, a PUT's `source_size` and `target_size` — which is `DECIMAL` with
precision 10 and scale 0, the type Snowflake's own drivers give the column of a result they build themselves; a
client reads it as it reads a NUMBER. A TIME or TIMESTAMP column — TIMESTAMP_NTZ,
TIMESTAMP_LTZ and TIMESTAMP_TZ alike — sends `precision` 0 and its fractional-second precision as `scale`, as
the account's own result metadata does, and Snowflake's drivers report that number as the column's scale:
`TIME(3)` sends 3, `TIMESTAMP_NTZ(0)` 0, a bare `TIMESTAMP_LTZ` and `CURRENT_TIMESTAMP` 9, `CURRENT_TIMESTAMP(3)`
3, and a SHOW command's `created_on` 3. A server that predates these digits sends 0 for every time and timestamp
column. Every other type **omits both fields**, as the account's own result metadata leaves them null there —
text, binary, FLOAT, BOOLEAN, DATE, VARIANT, OBJECT, ARRAY, VECTOR and an untyped NULL — except an interval
(below); a client reports such a column's precision and scale as unknown, or as 0 where its API has no way to
say so. A server before 0.3.0 sends 0 for both instead, which reads the same. `length` is sent for
a text (VARCHAR) or binary (BINARY) column only: its length in characters or bytes, the number Snowflake's own
driver reports as the column's precision and display size. `VARCHAR(9)` sends 9, a table's bare `VARCHAR`
16777216, a cast to bare `VARCHAR` 134217728, a table's bare `BINARY` 8388608, and a binary the plan never sized
— `TO_BINARY(…)`, a cast to bare `BINARY` — 67108864. Every other type omits the field, as does a server that
predates it.

`updateCount` is the affected-row count when the result is a DML statement's count grid (INSERT, UPDATE,
DELETE, MERGE) and `-1` for every other result — queries, DDL status lines, SHOW. A DML statement still answers
its Snowflake-shaped grid (`number of rows inserted`, …); `updateCount` is what says it IS one, so a query that
names its columns the same way is never taken for DML. A result without the field comes from a server that
predates it.

`jdbcUpdateCount` is what a JDBC client reports for the statement, as Snowflake's JDBC driver does: `-1` when the
statement answers rows to read — a query, SHOW, DESCRIBE, EXPLAIN, CALL, LIST, REMOVE, GET, PUT, an anonymous
block — and otherwise the update count `execute()` answers `false` for: the affected rows of an INSERT (one
target or several), UPDATE, DELETE or MERGE, every count of its grid added up; the rows a COPY INTO a table
loaded; and `0` for DDL, USE, SET, a transaction statement, an unload and every other statement. An EXECUTE
IMMEDIATE reports what the statement its text ran reports; for a text of several statements, each entry reports its
own statement's count, and the one row that stands for the text among other statements is rows to read (`-1`). The grid is sent either way — the JDBC driver hands
it back from `executeQuery` of a single statement — so a client that shows the status line and the count grid
can go on doing so. Always sent; absent means a server that predates the field, and the driver then treats every
result as rows, as it used to.

Cells cross as JSON values: numbers as numbers (a FLOAT as its double with every digit, `0.30000000000000004` for
`0.1 + 0.2`, as the account's default Arrow results carry it), BOOLEAN as a JSON boolean, VARIANT / OBJECT / ARRAY as
their JSON text, BINARY as upper-case hex text, VECTOR as its text (`[1.000000,2.000000,3.000000]`, an INT vector
`[1,2,3]`), a DECFLOAT as a JSON **string** of its text (`"1.5"`, `"3.3333333333333333333333333333333333333e-1"`,
`"1.23e7002"` — every one of its 38 digits kept for a client whose JSON numbers are doubles, read back as a decimal
the way Snowflake's drivers read the type; its column sends `precision` 38 and `scale` 0), and temporal values as
text:

| type | wire text |
|---|---|
| DATE | `2024-01-01` |
| TIME | `12:34:56`, plus `.fff`, `.ffffff` or `.fffffffff` when the value has a fraction |
| TIMESTAMP_NTZ | `2024-01-01 12:34:56.fff`, `.ffffff` or `.fffffffff` — as many fractional digits as the value needs, never fewer than three |
| TIMESTAMP_LTZ, TIMESTAMP_TZ | the same, followed by ` ±HHMM` |

The wire keeps the whole fraction of a second. The account's drivers DISPLAY three digits for a timestamp and
none for a TIME, so a client rendering display text cuts the fraction back (the JDBC driver's `getString` does).

A FLOAT cell is its double, and a client should read it as Snowflake's JDBC driver does with its default (ARROW)
results: this project's JDBC driver hands back Java's own text of it from `getString` (`0.30000000000000004`,
`3.0`, `1.0E18`, `-0.0`, `Infinity`), not the SQL text's shorter width, narrows it for `getLong`, `getInt` and
`getShort` (`getInt` of `1e18` is 2147483647), and refuses `getByte`, `getBoolean` and the temporal getters
(`Cannot convert value in the driver from type:REAL to type:byte, value=.`).

#### Intervals

An interval column — a TIMESTAMP difference, a projected unit-suffixed literal such as `INTERVAL '1' DAY` —
crosses under the family name Snowflake's own JDBC driver reports, with precision 0 and a `scale` that says
which fields the interval spans:

| `dataType` | `scale` | declared type |
|---|---|---|
| `INTERVAL_DAY_TIME` | 3 | `INTERVAL DAY(9) TO SECOND(9)` (a TIMESTAMP difference) |
| `INTERVAL_DAY_TIME` | 6 / 9 / 11 / 12 | `INTERVAL DAY(9)` / `HOUR(9)` / `MINUTE(9)` / `SECOND(9,9)` |
| `INTERVAL_YEAR_MONTH` | 1 / 2 | `INTERVAL YEAR(9)` / `MONTH(9)` |

(The driver's full code table, the compound qualifiers included, is `IntervalQualifier` in the engine.) Each
cell is a JSON **string** of plain decimal digits: a day-time interval's signed count of NANOSECONDS, a
year-month interval's signed count of MONTHS — `INTERVAL '1' DAY` is `"86400000000000"`, a timestamp difference
of a day and an hour `"90000000000000"`, `INTERVAL '1' YEAR` `"12"`. These are the numbers the account's own
JSON result rows carry for the type; a string keeps a count past 2<sup>53</sup> exact for clients whose JSON
numbers are doubles.

A client should read an interval column the way Snowflake's JDBC driver does with its default (ARROW)
results. What a cell becomes follows the column's storage width: a day-time interval stored in sixteen bytes
(DAY, HOUR, MINUTE, a timestamp difference — at their default nine leading digits, every day-time code but 12)
is a fixed-point count of nanoseconds, so `getString` is the digits and `getObject` a `BigDecimal`; an
`INTERVAL SECOND(9,9)` (code 12, eight bytes) is a `java.time.Duration` (`getString` `PT1S`); and a year-month
interval is a `java.time.Period` of its months, normalized (`getString` `P1Y2M` for fourteen). A day-time column
declared with few enough leading digits for its span to fit eight bytes (DAY(5), HOUR(6), MINUTE(8) or fewer) is
narrower than its code says — an `INTERVAL DAY(2)` is stored in eight bytes and read as a `Duration` (`PT24H` for a
day), while an `INTERVAL DAY(6)` is still sixteen. The wire carries no interval precision, so this project's
JDBC driver reads such a column by its declared width only in-process (`jdbc:frostlake:direct:` and
`jdbc:frostlake:file:`); over HTTP it reads every day-time code but 12 as the sixteen-byte kind. Only the
sixteen-byte kind answers the numeric getters (`getLong` and the narrower ones while the count fits,
`getBoolean` for 0 and 1); the others refuse them with
`Cannot convert value in the driver from type:INTERVAL_DAY_TIME to type:long, value=.` (SQLSTATE `0A000`, code
200038), naming `INTERVAL_YEAR_MONTH` for a year-month column and the getter's own type in place of `long`
(`to type:int, value={2}.` for `getInt`). `getColumnClassName` refuses every interval column (`No corresponding Java type is found for
java.sql.Type: 50006`); the type codes are 50006 and 50005. A client with no interval type of its own may
simply hand the digits back.

## Read-only requests

A client whose statements must change nothing says so, and the server judges it — from the parse of the text, not
from how it begins. A request with `"readOnly": true`, and every request of a session opened with
`"readOnly": true`, runs only when each statement of it is a query, a `SHOW`, a `DESCRIBE` or an `EXPLAIN` and
none reaches a write another way. Otherwise it is refused before anything runs — 200, `success: false` — in a
sentence that says why (the account has no such switch, so the words are Frostlake's):

| request | refusal |
|---|---|
| a statement of another kind — a DML, a DDL, `CALL`, a block, `SET`, `USE`, a transaction statement — alone or among queries | `Read-only request: a statement that begins with DELETE may write. Only a query, SHOW, DESCRIBE and EXPLAIN run.` |
| a query that reads a sequence's `NEXTVAL`, however it is spelled | `Read-only request: NEXTVAL moves a sequence.` |
| a query that calls `TO_QUERY`, whose text may be a `CALL` | `Read-only request: TO_QUERY may run a procedure.` |
| a query that calls a system function that acts — ending a session or a transaction, cancelling a query, setting a task's return value, resuming a task's dependents | `Read-only request: SYSTEM$ABORT_SESSION may act on the server.` |

`USE` and `SET` are refused with the rest: they change the session, and a read-only request leaves it as it was.
A text that does not parse is refused for its syntax, as any request is.

A stored procedure called in a FROM clause runs — `SELECT * FROM TABLE(p())` is a query — and is held to the same
rule as it runs: its statements may read and may not write (see "What a procedure called in a FROM clause may
run" in `functions.md`). What a read-only request reaches while it runs is checked there too, so a statement that
is none of the four is refused wherever a procedure's body or an `EXECUTE IMMEDIATE` text holds it.

The server uses the same judgement to choose its lock: a request that only reads runs beside other readers, and
anything else alone.

Requests that wait for the engine are given it in phases, not in the order they came: the requests that run alone
go one after the other, then every request that only reads and waits runs together. A request that only reads
starts at once while nothing waits to run alone; once something does, it waits for the readers that run, then for
the requests that wait to run alone - each once - and then runs with every other reader that waits. A request that
runs alone waits for the readers that run when it comes, never for one that comes later, and one that comes while
others run alone and readers wait for them runs after those readers. So the queries that wait behind a stream of
short loads run together, not in the small groups the loads happened to part them into, and neither side keeps the
other waiting for good. A long query still delays the load that waits for it, and with it every query that came
after that load: while loads keep coming, the queries run in rounds as long as the longest query of each.

## Sessions

A session holds the current database and schema, session variables, `ALTER SESSION` settings and an open
transaction. It lives until it is released or has been idle for `http.session.idleTimeoutMinutes` minutes: 240 by
default, Snowflake's four hours (a session policy's `SESSION_IDLE_TIMEOUT_MINS` defaults to the same), and 0 keeps
every session until it is released. Any request that names the session counts as activity, a heartbeat included,
and a session is not idle while a request of it runs or waits to run: it idles from the end of its last request.
The idle sweep runs a quarter of the timeout apart, at least a second and at most five minutes, so a session ends
within that much of reaching its timeout. Ending one rolls back a transaction it left open; while another
session's statement keeps the engine, the idle session is ended for its clients at once and its transaction is
rolled back as soon as the engine is free. What a session created TEMPORARY is dropped as it ends; a session in
which nothing ran that could create an object - its requests only read, wrote rows, began and ended transactions or
changed the session itself, in no more than sixteen different statements beside its queries - holds nothing to drop
and ends without waiting for the engine. A request that came
before its session ended and reaches its turn only afterwards does not run: it is answered as a failed statement
(200, `success: false`) with `Session no longer exists.  New login required to access the service.`.

- A request without `sessionId` runs in a new session; the response's `sessionId` names it, and `newSession` is
  `true`.
- A request whose `sessionId` names a live session runs in it (`newSession: false`).
- A request whose `sessionId` names no live session — idle-expired, released, or from before a server restart —
  is refused (404), and nothing runs: the context the client set up earlier is gone, and running the statement
  in a fresh session would put it somewhere the client never chose. The client drops the id and starts over:
  a request without `sessionId` gets a new session, where it re-establishes its scope.
- A request that sets `requireSession: false` asks for the old lenient answer instead: it runs in a FRESH
  session started under that id at the server's default database and schema, and answers `newSession: true`.
- `newSession` is on every answer that names a session, so its presence tells a client the server understands
  `requireSession` and releases a session on `DELETE /api/sessions/{id}`. Some servers that answer `newSession`
  still started a fresh session for an unknown id unless `requireSession: true` was set, so a client that relies
  on the refusal sends `requireSession: true` explicitly once it has seen `newSession`: every such server
  refuses then.
- `SYSTEM$ABORT_SESSION(<CURRENT_SESSION() of a session>)` ends that session as `DELETE /api/sessions/{id}`
  does, once the request that called it is answered: its open transaction is rolled back, and its next
  request is refused (404). A session may abort itself; the request still answers. Another user's session needs
  OWNERSHIP of that user or an account administrator.

### `POST /api/sessions`

Starts a session. The optional body names where it starts, each name an identifier reference as it would be
written in SQL — a bare name folds to upper case, a double-quoted one keeps its case:

```json
{"database": "\"my db\"", "schema": "PUBLIC", "readOnly": true}
```

`readOnly: true` opens the session **read-only**: once it is placed in its database and schema, every request in
it is held to the read-only rule, whatever the request itself says (see *Read-only requests*).

It answers `{"success": true, "sessionId": "…", "newSession": true, …}`. When the database or schema selects
nothing, it answers `{"success": false, "errorMessage": "…", "sessionId": null}` and leaves no session behind.

### `GET /api/sessions/{id}`

Tells where the session stands: `{"success": true, "sessionId": "…", "role": "…", "warehouse": "…", "namespace":
{"database": "…", "schema": "…", "user": "…"}}`, a name null where the session has none; or 404
`{"success": false, …}` when the id names no live session. No statement runs in the session, so `LAST_QUERY_ID()` still
names the client's own. The database and schema are the ones the session keeps, as in every answer's `namespace`;
`CURRENT_DATABASE()` is NULL where the role does not see them.

### `DELETE /api/sessions/{id}`

Releases a session, rolling back a transaction it left open: 200 `{"success": true, …}`, or 404
`{"success": false, …}` when the id names no live session.

### `POST /api/sessions/{id}/heartbeat`

Marks the session as in use, which puts off its idle timeout; nothing runs. It answers 200
`{"success": true, "sessionId": "…", …}`, or 404 `{"success": false, …}` when the id names no live session.

### `POST /api/sessions/{id}/cancel`

Cancels the statement the session is running: it ends with `SQL execution canceled` (`sqlState` `57014`,
`errorCode` `604`), and the session runs its next statement as usual. The cancel never waits for the statement it
cancels. It answers 200 `{"success": true, "sessionId": "…", …}` whether or not a statement was running, or 404
`{"success": false, …}` when the id names no live session.

### Canceling a statement

Frostlake's JDBC driver ends a statement the way the account's driver does: `Statement.setQueryTimeout(n)` sends
`queryTimeout` with each statement, and `Statement.cancel()` from another thread sends the cancel above. Either way
the driver raises `SQL execution canceled` with SQLSTATE `57014` and code `604`, and a statement the session's
`STATEMENT_TIMEOUT_IN_SECONDS` ended with `57014` and `630`. A statement canceled while it still waits for its turn -
behind another statement of its session or connection, or for the engine - does not run when its turn comes: it
ends the same way and writes nothing.

### Keeping a session alive

A session that sets `CLIENT_SESSION_KEEP_ALIVE = TRUE` with `ALTER SESSION` reports it on every `/api/execute`
answer, as `clientSessionKeepAlive`, and so does its `CLIENT_SESSION_KEEP_ALIVE_HEARTBEAT_FREQUENCY`, as
`clientSessionKeepAliveHeartbeatFrequency`. Each is absent while the session has not set it.

Frostlake's JDBC driver keeps a session alive the way the account's drivers do. With `CLIENT_SESSION_KEEP_ALIVE` on,
it sends a heartbeat every `CLIENT_SESSION_KEEP_ALIVE_HEARTBEAT_FREQUENCY` seconds (3600 by default, kept within
the 900 to 3600 Snowflake documents), so the session outlives the idle timeout for as long as the connection is
open. The connection's properties or URL turn it on (`CLIENT_SESSION_KEEP_ALIVE=true`, any case), and so does the
session's own `ALTER SESSION`, which takes precedence once it sets the parameter. Closing the connection stops the
heartbeat, and a session the server no longer holds stops it too.

### Column labels

A session that sets `CLIENT_RESULT_COLUMN_CASE_INSENSITIVE = TRUE` with `ALTER SESSION` reports it on every
`/api/execute` answer, as `clientResultColumnCaseInsensitive: true`; the field is absent while the session has not set
it TRUE.

Frostlake's JDBC driver reads a column label the way the account's driver does: by its exact spelling, so
`getInt("x")` over a column named `X` is `Column not found: x`. Once an answer reports the parameter, a label names
the first column it matches ignoring case for the rest of the connection; a later `FALSE` or `UNSET` leaves it so, as
it leaves the account's driver.

### The session's time zone

Every `/api/execute` answer carries `timezone`: the zone the session's `TIMEZONE` names once the request has run, its
own or the one it inherits from its user or the account, as `"America/Los_Angeles"`.

Frostlake's JDBC driver reads temporal cells the way the account's driver does, and some of those reads need that
zone. A TIMESTAMP_LTZ or TIMESTAMP_TZ cell is read by `getTimestamp`, `getDate`, `getTime` and `getObject` as the
moment it names, printed at the wall clock of the session's zone or of the value's own offset. A TIMESTAMP_NTZ cell
read by `getTime` is its wall clock in the session's zone. A DATE read by `getObject` is the session's midnight, and
read with a Calendar it is the session's midnight shifted by the Calendar's offset. A client that reads none of these
can ignore the field.

### `GET /api/sessions`

`{"activeSessions": 3}`.

## Authentication

Off by default: any request opens a session, which runs as the engine's own user with every right
([scope.md](scope.md)). With `http.authentication=password` in `frostlake.properties` the server asks who a
session is for:

- A request that opens a session — `POST /api/execute` naming no session, `POST /api/sessions`, a REST API call —
  carries `Authorization: Basic <base64 of user:password>`. The name is a user's login name, in any case, and the
  password that user's. The session runs as that user, in the user's `DEFAULT_ROLE` where the user was granted
  it and in `PUBLIC` otherwise, with the secondary roles `DEFAULT_SECONDARY_ROLES` names: the user's roles decide
  what the session reaches.
- A request whose name and password stand for nobody — an unknown name, a wrong password, a user with no password
  or a disabled one — is answered `401` with `WWW-Authenticate: Basic` and the account's sentence for a failed
  login, `Incorrect username or password was specified.` Nothing runs and no session is opened.
- A request naming a session resumes it by its id alone, which the server chose and only the user who opened it was
  told. Once that user is disabled or dropped the session is served no further: it answers as one that is not there
  (404), and a Snowflake driver's as an expired one (`390112`). A request cannot name the id of a session to open, and
  a session nobody signed in to is no session to a request.
- A Snowflake driver's login gives its `user` and `password` as it gives them to an account, and is refused with
  the account's code `390100`. Key-pair and OAuth logins are not read.
- `GET /api/sessions` asks for a name and a password too; `GET /api/health` asks for nothing.
- The session starts in the user's `DEFAULT_WAREHOUSE` and `DEFAULT_NAMESPACE` - a database, which enters no
  schema, or a database and a schema - as far as what they name is there and the session's roles, the secondary
  ones in use included, may use it: a warehouse or a database that is
  missing or not the role's leaves the session in none, and a schema that is leaves it in the database with no
  schema (live-verified). A login that names its own database, schema or warehouse starts there instead.
- A Snowflake driver's login naming a disabled user is refused `User access disabled. Contact your local system
  administrator.` (`390101`), whatever its password.
- A REST result handle (`GET /api/v2/results/{handle}`) is answered to the user whose session ran its operation;
  another user's is `404`, as a handle nobody issued is.
- A stage file's URL (`/api/files/…`) is served to a user who gives a name and a password; one that names its
  stage (`BUILD_STAGE_FILE_URL`) only to a user whose role may see that stage, `403 AccessDenied` otherwise.
- The JDBC driver sends its `user` and `password` properties
  (`DriverManager.getConnection(url, "ALICE", "…")`), and a refused pair fails the connection with SQLSTATE
  `08001` and code `390100`.

The first user is created before the server takes requests: by the init script (`-f init.sql`), which runs as the
engine's own user, or in a persisted catalog. A password crosses the plain listener as it is written, so serve
HTTPS (`http.tls.port`) wherever the network is not yours.

## Host lockdown

Off by default: a Java, Scala or Python handler runs inside the server with the server's own reach of its host,
and `PUT` and `GET` read and write the server's file system, so whoever may issue a statement acts as the server's
operating-system user. With `host.lockdown=true` in `frostlake.properties` the engine refuses all of that:

- `CREATE FUNCTION` and `CREATE PROCEDURE` in `LANGUAGE JAVA`, `SCALA` or `PYTHON`, the anonymous
  `WITH … AS PROCEDURE … CALL` included, are refused: `LANGUAGE JAVA handlers are refused on this server:
  host.lockdown is on, and such a handler runs with the server's own access to its host.`
- A handler in one of those languages that the catalog already holds - from a persisted catalog, say - is refused
  the same way where a statement would compile, load or run it.
- `PUT` and `GET` are refused, over every endpoint: `PUT is refused on this server: host.lockdown is on, and PUT
  reads and writes the server's own file system.` Files reach a stage by being placed under its directory
  (`stage.internal.localRoot`, `stage.s3.localRoot`) or in the bucket the stage reads through.
- `stage.file.urlEnabled` counts as off: no stage is created or altered onto a local URL, and no routine imports
  from a local path.

SQL and Snowflake Scripting routines work as before, and so do JavaScript handlers, which have no way to the host.
The setting covers the whole engine - the init script, tasks and every session - and is meant to go with
`http.authentication=password` wherever the port is reachable by anyone but you.

## `GET /api/health`

200 with `"status": "healthy"` and the number of open sessions (`"activeSessions"`) while the server serves. It asks
for no credentials and reads no data, so it suits a liveness probe. Give the probe a timeout, and read a refused
connection as a server that is not there: a server that cannot serve closes its port, it does not keep it open (see
below).

## `POST /api/replication/check`, `POST /api/replication/copy`

What another Frostlake account's server asks for a database replicated to it ([replication.md](replication.md)); not
meant for other clients, and its answer may change with any version. The body names the account asked, the database
and the account that asks:

```json
{"account": "MYORG.ACCOUNT1", "database": "SALES",
 "askingOrganization": "MYORG", "askingAccount": "ACCOUNT2", "askingLocator": "LOC2"}
```

An account that refreshed before may name what it holds in `heldRun`, `heldState` and `heldMarks`: tables it holds are
answered without their rows, and a database that stands as it did is answered `204`.

`check` answers `200` with `{}`, `copy` answers `200` with the database as `application/x-frostlake-database-copy`,
packed where the request accepts `gzip`. A refusal is `422` with its sentence in `errorMessage`. Where sessions are
signed in to, both ask for `Authorization: Basic` of a user granted ACCOUNTADMIN: `401` without one, `403` for
another user.

## Scheduled work: dynamic tables, tasks and alerts

The engine's scheduler is what refreshes a dynamic table once its target lag has passed, fires a started task on its
schedule and evaluates a started alert. **The server started as its own process - `data/start-http-server.sh`, the
Docker image, `java … dev.frostlake.http.DatabaseHttpServer` - starts the scheduler as it starts**, so its clients need
do nothing:

- a dynamic table whose `TARGET_LAG` is a duration (`'1 minute'`, `'2 hours'`) is refreshed once that long has passed
  since its last refresh - or since it was created, for one that has never refreshed. The scheduler looks every 10
  seconds, so a refresh starts within 10 seconds of the lag passing. A table with `TARGET_LAG = DOWNSTREAM` refreshes
  when a table that reads it does, and a suspended table waits for its `RESUME`. Each such refresh is listed by
  `INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY` with `REFRESH_TRIGGER = 'SCHEDULED'`, the refreshes of the
  dynamic tables it reads first among them;
- the tasks and alerts that were started (`ALTER TASK … RESUME`, `ALTER ALERT … RESUME`) when a server that keeps its
  state (`--data <dir>`, `durability.walEnabled`, `persistence.enabled`) stopped are armed again when it starts, and the dynamic
  tables it restored are refreshed as their lags pass.

`tasks.autostart=false` in the server's configuration (with the launch script,
`FROSTLAKE_JAVA_OPTS="-Dtasks.autostart=false"`) leaves the scheduler down, for a run whose tables must change only
when a statement says so: nothing refreshes on a lag then, until the first `ALTER
TASK … RESUME` or `ALTER ALERT … RESUME` starts the scheduler, which from then on refreshes the due dynamic tables
too. `ALTER DYNAMIC TABLE … REFRESH` refreshes a table at any time, scheduler or not.

**An engine inside an application starts no scheduler by itself** - `new DatabaseEngine()`, a
`jdbc:frostlake:direct:<name>` or `jdbc:frostlake:file:<dir>` connection, the console's engine
(`data/frostlake-console.sh`), and a server the application makes with `new DatabaseHttpServer(config)` or
`SnowflakeEndpoint`: it spawns no timer thread until it is asked to, and creating,
resuming or restoring a dynamic table does not ask. There the scheduler starts with `tasks.autostart=true` in the
configuration the engine is given, with `DatabaseEngine.startTaskScheduler()`, or when a task or an alert is resumed;
until then a dynamic table changes only by `ALTER DYNAMIC TABLE … REFRESH`, whatever its target lag. The same holds
after a restart, whichever kept the engine's state: tasks and alerts come back started where they were, and run once the
scheduler is asked for (a `RESUME` of any of them arms them all). The write-ahead log replays an earlier `RESUME` and
starts nothing by it.

A refresh that follows the change of its input holds the engine alone only to look at what changed and to publish
what it computed; it computes holding nothing, and queries, loads and DDL of the sessions run meanwhile
(`docs/dynamic-tables.md` has the steps, when a refresh keeps the engine - a refresh by the table's whole query,
`dynamicTables.refreshBesideRequests=false` - and what the write-ahead log keeps of a refresh). A refresh that keeps the engine
holds it alone, so every other statement waits for it. The scheduler takes the engine once for
each due table - its refresh and, inside it, those of the dynamic tables it reads - and lets the statements that
waited meanwhile run before it takes the engine for the next: a statement waits for one table's refresh, not for
every due table's. Due tables that read a common dynamic table are refreshed in one turn, one after the other: the
table they share is refreshed for each of them, and finds nothing new the second time unless rows came to its input
while it computed with the engine let go. With `concurrency.parallelWrites=true`, on a server that keeps neither a write-ahead log nor a
snapshot directory, the scheduler's refreshes and an `ALTER DYNAMIC TABLE … REFRESH` sent on its own share the
engine: no statement waits for one to begin, and what each step of a refresh holds of the data instead is in
`docs/dynamic-tables.md`.

## Running out of memory

Every row lies in the one heap all sessions share, and a heap that is full fails whichever thread asks for memory
next. Before that happens the server [stops the statement that holds the most](#the-statement-that-fills-the-heap).
Where the heap runs out all the same, what the server does depends on which thread that is. (A JVM started with `-XX:+ExitOnOutOfMemoryError`,
as the launch script starts it, ends at the first such Error instead - see [Launch flags](#launch-flags).)

- **A statement.** The statement fails, alone: `SQL execution error: the statement ran out of memory. Set
  query.memory.limitMb to refuse such a statement before the heap is full.` - a 200 with `"success": false` here, a
  failed statement to every driver. What it changed is undone and its locks are let go; its session keeps its
  transaction and runs its next statement, and the other sessions go on. What the statement built is garbage by then,
  so the heap is the others' again. `query.memory.limitMb` refuses a greedy statement before it gets that far.
- **A request, outside its statement** - as its answer is put together, say. `/api/execute` answers 500 with the
  Error's message. The Snowflake driver's endpoints answer a failed statement, code 000603, `The server could not
  answer the request: java.lang.OutOfMemoryError: Java heap space`: that driver sends again a request answered with
  a 500, and would run the statement once more with every attempt.
- **A listener.** The thread a listener accepts connections on is ended by the Error, and nothing would accept on
  its port again. The server does not stay up like that: it logs the reason at ERROR (`The listener thread … ended:
  the server can accept no request any more and closes its ports`) and closes its ports - the HTTPS listener's too -
  so a client is refused at once, not left waiting. Then:
  - the standalone server (`DatabaseHttpServer`'s `main`, which `data/start-http-server.sh` runs) **ends its process
    with exit status 3**, so that whatever started it - a supervisor, a container, a CI step - sees it gone and can
    start it again. The exit is the orderly one: the server stops and the engine saves what it persists; a process
    that has not ended ten seconds later is halted, with the same status;
  - a server inside an application (`new DatabaseHttpServer(…)`, `SnowflakeEndpoint`) never ends the JVM it runs in.
    It stays stopped, its engine and sessions untouched, `getFailure()` answers the Error, and
    `setFailureHandler(…)` has the application told - `new ExitOnServerFailure()` is the standalone server's
    answer, for an application that wants the same.

### The statement that fills the heap

One oversized statement would fail its neighbours too, and have them wait for one full garbage collection after the
other. So once a full collection leaves 90% of the heap in use, the running statement that holds the most is canceled:

```
SQL execution canceled: the server had 95% of its 900 MB of memory in use and this statement held the most, about 640 MB.
Give the server more memory (-Xmx), or have such a statement refused earlier with query.memory.limitMb;
query.memory.guard and query.memory.guardPercent govern this stop.
```

It ends as any canceled statement does - vendor code 604, SQLSTATE 57014, its changes undone, its locks let go, its
session and its session's transaction going on, and no handler of a block goes on past it - and the log has a WARN line
with its query ID, its session, about what it held and how full the heap was.

- **What counts is data, not garbage.** Only a collection of the whole heap says how much of it is in use, and the JVM
  makes one when it has no room left. A server with much table data and a heap that collections empty loses no statement.
  (Under the Parallel collector the size named is less than `-Xmx`: what its survivor spaces leave.)
- **Which statement** is estimated: what each collection leaves more than the one before is laid to the statements that
  allocated meanwhile, less to one whose earlier allocations came and went. Of several large statements side by side
  the second largest may be the one stopped.
- **One at a time.** The next is looked for only if a collection after the first one's end finds the heap full still.
- **Not a statement that holds less than a twentieth of the heap**: where the tables themselves fill the heap, stopping
  statements frees nothing. Nor one that is committing, nor a statement a restart replays from the log.
- **It cannot help** against one allocation larger than what is left - an array or a text of hundreds of megabytes -
  which fails its own statement as below, nor under ZGC and Shenandoah, whose collections do not tell data from
  garbage; it stops nothing there. A `LANGUAGE PYTHON` handler run by CPython holds its memory in another process.

`query.memory.guard=false` turns it off, and `query.memory.guardPercent` (90) sets when it acts: lower stops earlier,
while the neighbours still have room, and higher lets a large statement that would just fit end. `query.memory.limitMb`
is the limit for each statement, whatever the heap holds; it is judged first, and off by default.

A heap filled by one statement is free again once that statement has failed. A heap filled by the tables themselves
is not, and every statement that needs memory then fails until rows are deleted or the server is started with more
(`-Xmx`).

### Launch flags

`data/start-http-server.sh` starts the server with `-Xmx8g -XX:+ExitOnOutOfMemoryError`, and adds the options
`FROSTLAKE_JAVA_OPTS` holds after its own, so that one given there wins:

```
FROSTLAKE_JAVA_OPTS="-Xmx16g" data/start-http-server.sh
FROSTLAKE_JAVA_OPTS="-XX:-ExitOnOutOfMemoryError" data/start-http-server.sh     # a statement fails alone
```

- `-XX:+ExitOnOutOfMemoryError` has the JVM end at the first `OutOfMemoryError` in any thread, with **exit status
  3** (the status the server itself ends with when a listener is lost) and one line on standard output, `Terminating
  due to java.lang.OutOfMemoryError: Java heap space`. No shutdown hook runs. It is the launch script's default
  because an Error can end more than a listener: a timer of the server that meets one - the sweep that refreshes
  dynamic tables, a task's schedule, the periodic save - stops for good without a word, and the server would go on
  answering with that part of it gone. The price is that a statement which would have failed alone takes the server
  with it, and with it every table that is not persisted (`--data <dir>` persists them); `query.memory.limitMb` keeps such a statement from
  reaching the heap's end either way, and [the guard](#the-statement-that-fills-the-heap) stops most of the others
  before it, but not one that asks for more at once than is left.
- `-XX:-ExitOnOutOfMemoryError` leaves the handling above in force: a statement fails alone, and the process ends
  only when a listener is lost.
- `-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=<dir>` writes the heap to a file first, to see what filled it.

A server started another way - `java -cp … dev.frostlake.http.DatabaseHttpServer`, a container's entrypoint - takes
the same options on its own command line.

### Heap size

Every table lies in the heap, so the heap's size decides how much data a server holds, and two thresholds of the
JVM decide how many bytes each row takes of it:

- **Up to `-Xmx31g` a reference takes four bytes.** From `-Xmx32g` on the JVM switches compressed object pointers
  off, every reference takes eight, and the same tables take about **1.44 times** the bytes (measured on tables of
  JSON documents, which are mostly references): a server given 32 GB holds less than one given 31 GB, and a heap of
  40 GB holds what 28 GB did.
- **`-XX:ObjectAlignmentInBytes=16` keeps references at four bytes up to 64 GB** (`-Xmx63g`), at the price of
  objects padded to sixteen bytes: about **1.20 times** the bytes of the small-heap layout, against 1.44 without
  the option. Between 32 and 64 GB it is the cheaper of the two; below 32 GB leave it out.

```
FROSTLAKE_JAVA_OPTS="-Xmx31g" data/start-http-server.sh                                   # four-byte references
FROSTLAKE_JAVA_OPTS="-Xmx60g -XX:ObjectAlignmentInBytes=16" data/start-http-server.sh     # still four bytes
FROSTLAKE_JAVA_OPTS="-Xmx100g" data/start-http-server.sh                                  # eight bytes: 1.44 times
```

What a table of JSON documents holds for each row: the document's tree alone, no text of it; the keys of its
objects once for all objects of the same keys; a short text read a moment ago once; and each inner object or array
that another row's document holds alike - the same keys in the same order with the same values - as that row's own
object. The last is found through a table of 262,144 places which by itself keeps at most 96 MB of documents alive
and is let go when it would keep more; `-Dfrostlake.values.shareObjects=false` switches it off, should a load ever
need to be read without it. A shared part is never written into: a function that changes a document answers a new
one.

## The Snowflake JDBC driver

The Snowflake JDBC driver (`net.snowflake:snowflake-jdbc`) connects to this server as it is, by the server's
address:

```
jdbc:snowflake://127.0.0.1:18082/?account=frostlake&ssl=off
```

`ssl=off` (or writing the scheme, `jdbc:snowflake://http://127.0.0.1:18082/?account=frostlake`) keeps the driver
on plain HTTP. The account is any name: the driver requires one, and with no `account` it takes the host's first
part. Any user and password log in, as nothing here is authenticated. `db`, `schema`, `role` and `warehouse` are
set as a USE sets them - save that a `db` enters no schema of its own: the session stands in the `schema` named
beside it when that is there, and in none otherwise, as on the account; a `db`, `schema` or `warehouse` that names
nothing usable is left unset, while a `role` the session cannot take (one that does not exist, or is not granted)
refuses the login with vendor code 390189, SQLSTATE 08001, as the account does - and the session parameters the connection carries (`TIMEZONE`, the output formats, …) as
ALTER SESSION sets them. Each is read by the parameter's own kind, whatever type the driver wrote the value in: the
driver sends a property given as text - `USE_CACHED_RESULT=false` in the URL or a properties file - as text, so a
BOOLEAN parameter takes `"false"` as it takes `false`, a NUMBER parameter `"3"` as it takes `3`, and a STRING
parameter the text of a number or of a boolean. A name that is no session parameter's and a value its parameter does
not take (`WEEK_START=many`, a time zone nobody knows) are left out: the login stands, the parameter keeps its
default, and no statement is run or logged as failed on its account. A `MULTI_STATEMENT_COUNT` among them is the
count the session's requests are held to from then on. `disablePlatformDetection=true` spares the driver its
cloud-metadata lookups at connect.

| Endpoint | What it does |
|---|---|
| `POST /session/v1/login-request` | Opens a session; its token is the session's id. Answers the session parameters the driver renders values by: the output formats and the zone - the session's own, else the account's (UTC here) - the account's flags for reading dates and timestamps in that zone, and its result size limits (128 MB), which `getMaxCharLiteralLength` and `getMaxFieldSize` answer. |
| `POST /queries/v1/query-request` | Runs a statement in the session the token names, its bindings written in, and answers its result: each column's type, and the rows as an Arrow stream (a query's) or as JSON cells in the driver's internal form. A refusal carries its SQLSTATE and vendor code. |
| `GET /queries/{id}/result` | One statement's result of a text of several (the driver asks for those with `MULTI_STATEMENT_COUNT`), or the text's own answer under its own ID, which lists its statements' IDs (`getChildQueryIds`). |
| `GET /monitoring/queries/{id}` | A query's status, read from the query history: RUNNING, SUCCESS, or FAILED_WITH_ERROR with its error (the driver's `getQueryStatus`, and what an asynchronous statement and a statement of several are followed by). Its `sqlText` is the statement as the history keeps it: the first 100,000 characters of a longer one. |
| `POST /queries/v1/abort-request` | Cancels the statement whose request the body names (`{"requestId": "<the id the statement was sent under>"}`), running or still waiting for the session; with no `requestId`, the session's running statement (`Statement.cancel()`). |
| `POST /queries/{id}/abort-request` | Cancels the statement of that query ID, which the driver for Node.js sends once it knows the ID - of an asynchronous statement, or of a query it reads the result of. No body is read. The statement that runs under the ID ends, in whichever session it runs, where the session of the token may cancel it as its `SYSTEM$CANCEL_QUERY` may (its own user's statements, and those on a warehouse it holds OPERATE on); an asynchronous statement that still waits for its session or for the engine ends before it runs. An ID nothing runs under any more, or one the session may not cancel, cancels nothing. The answer is the same in each case: `{"data": null, "code": null, "message": null, "success": true}`. |
| `POST /session?delete=true` | Ends the session. |
| `POST /session/heartbeat`, `POST /session/token-request` | Keep the session and renew its token. |
| `POST /telemetry/send` | Accepted and dropped. |

The endpoints marked `POST` above take no other method: a `GET` of the login, which any page could make an image
request to, is answered `405` and opens no session. The login and each statement's answer tell the driver the role
the session runs as (`getRole()`), the one a `USE ROLE` moved it to included.

A query's rows come in the format the account answers the login's client (`CLIENT_APP_ID`) in, each client
reading a format parameter of its own and no other's: `JDBC` (`JDBC_QUERY_RESULT_FORMAT`), `PythonConnector`
(`PYTHON_CONNECTOR_QUERY_RESULT_FORMAT`), `Go` (`GO_QUERY_RESULT_FORMAT`) and `ODBC` (`ODBC_QUERY_RESULT_FORMAT`)
take Arrow (`rowsetBase64`) unless their parameter says `JSON`; `.NET` takes JSON unless
`DOTNET_QUERY_RESULT_FORMAT` says `ARROW`; any other client - Snowflake's Node.js driver, which reads no Arrow,
among them - takes JSON whatever a parameter says. Every other answer comes as a JSON `rowset`, as the account sends
it: a status, a DML statement's counts, a SHOW, a DESCRIBE, an EXPLAIN, a CALL's or a block's answer, and each
result of a text of several. The driver reads a text of several's statements back by their query IDs, and the
server keeps them for it by request: a text however long keeps every statement's result, readable only to the user
who ran it, until `http.snowflake.keptRequests` (256 by default) later requests have come. A DML answer that changed
rows carries them in `stats` (`numRowsInserted`,
`numRowsDeleted`, `numRowsUpdated`, `numDmlDuplicates`); Snowflake's Python connector reads a DML statement's
`rowcount` from that JSON rowset. Each Arrow column is the vector the driver's reader takes for its
type - a whole or fixed-point number as 64-bit integers, or 128-bit decimals for a batch holding a number past them
(so every whole number of that batch reads as a `BigDecimal`, as on the account), a TIMESTAMP as seconds and
nanoseconds, a DECFLOAT as its significand and exponent - so the driver's getters answer as against the account: a
FLOAT's `getString` is Java's text of the double on Arrow, its SQL text (`0.3`) on JSON. A result holding a GEOGRAPHY
or a GEOMETRY comes as JSON. Reading Arrow, the driver needs `--add-opens=java.base/java.nio=ALL-UNNAMED` on JDK 16
and later, as it does against the account; a client without it connects with `JDBC_QUERY_RESULT_FORMAT=JSON` among its
properties, or sets it with ALTER SESSION.

A describe-only request (what the driver sends for a prepared statement's
`getMetaData()` before it runs, or for a batch) answers the statement's columns without running it: a query, a SHOW
or a DESCRIBE is compiled over no rows, each placeholder read as a one-character text (so `SELECT ? AS p` is a
VARCHAR(1) and `?::DATE` a DATE); an INSERT, UPDATE, DELETE or MERGE answers the counts it reports; ALTER SESSION
answers no column and other statements a `status` text. Every placeholder is described as a text, and a statement
that does not compile is refused at the describe, as on the account.

A batch of an `INSERT … VALUES` is bound as arrays and runs as one statement: all of its rows go in or none do, a
value no column takes refused as the INSERT refuses it (`DML operation to table T failed on column X with error: …`),
and a bind that is not a whole value of the first VALUES row - `(? + 1)`, or a bind in a later row - is refused where
it stands, `Bind variable ? not set.`. The batch of any other statement runs row by row, as against the account.

PUT and GET are carried out by the driver itself: the server answers the statement with the transfer, and the driver
moves the files and builds the result rows, as it does against the account. Where the files go depends on the driver
and on how it reached the server:

- **Through the server's object store**: a driver that logged in over `http.tls.port`, and JDBC from version 4 over
  plain HTTP too, sends and fetches the files through the server, under `/stage-objects/`, which speaks the part of
  Amazon S3's interface the drivers use (path-style addresses, a HEAD before an upload, multipart uploads, listings,
  downloads whose tag is the MD5 of the bytes sent). The client and the server need not share a file system, the files
  travel encrypted as they do against the account (`ENCRYPTED` and `DECRYPTED`, or an empty `encryption` for a stage
  of `ENCRYPTION = (TYPE = 'SNOWFLAKE_SSE')`), and a file enters its stage only once it has arrived whole. The address
  holds an identifier that only the statement's answer gives away, and is forgotten an hour after its last use. The
  driver reaches it at the host the statement was sent to: `http://<host>` over plain HTTP, the bare host over TLS,
  which the drivers reach over HTTPS. JDBC, Go, .NET and Node.js move files this way over TLS.
  `http.maxRequestBytes` does not bound these files.
- **Through the same store, as Google Cloud Storage's**: the Python connector from version 5, which takes no directory,
  sends and fetches the files this way over plain HTTP and over TLS, and the Go driver fetches a GET's files this way
  over plain HTTP. The files move unencrypted and `encryption` is empty; the rest is as above. The part of the
  interface served is a file's HEAD, its upload with `x-goog-meta-*` metadata and `x-goog-if-generation-match: 0`, and
  its download, whole or one `Range` of it.
- **Through the stage's directory**: every other driver over plain HTTP, the Go driver's PUT, and any request through a
  proxy that says it forwards (`X-Forwarded-Proto`, `X-Forwarded-Host`, `Forwarded`), whose address the server cannot
  vouch for. It is given the stage's own directory on this machine as its local-filesystem stage type, so the client and
  the server have to share one file system; the files move unencrypted, `encryption` is empty, a statement may meet a
  file that is still being written, and a stage file that other names continue (`dir` beside `dir/g`) goes by its place
  in the stage's directory.

Each answer carries the statement type the driver tells a result set from an update count by, so `execute()` answers
as against the account: rows for a query, SHOW, DESCRIBE, CALL, LIST, GET, PUT and REMOVE, an update count for DML,
COPY and every other statement. An EXECUTE IMMEDIATE answers as the statement its text ran, and one of several
statements, in a request that allows several, hands back each statement's answer; a `->>` chain answers as its last
statement. `setMaxRows` bounds the rows a statement hands back, as the driver asks for them with each statement.

`executeAsyncQuery` is answered at once with the query ID the statement runs under (code 333334); the statement runs
on the server, and the driver follows it by its ID - `getQueryStatus`, and reading the result set, which waits for the
statement and reads its rows with RESULT_SCAN. `createResultSet(queryId)` reads an earlier query's rows the same way.
The session's other requests wait for an asynchronous statement, as each request of a session waits for the one
before.

A VECTOR column is described with its dimension and its element type, and comes as its elements: on Arrow a list of
32-bit floats or integers, which `getString` reads as `[1.5,2.0]` and `getArray` as a FLOAT or INTEGER array; on JSON
as its text, `[1.500000,2.000000]`. An interval column is described with its fields (the scale) and the digits of its
leading field and fraction (the precision), and comes as its months or nanoseconds, on Arrow in the width its type is
stored in: an interval stored in 64 bits or fewer reads as a `java.time.Period` or `Duration`, a wider day-time one
(`INTERVAL DAY TO SECOND`) as its nanoseconds, as on the account. A structured ARRAY, OBJECT or MAP is described and
read as the semi-structured value it holds - a MAP as an OBJECT - as the account answers a driver. A semi-structured
value is laid out at the session's JSON_INDENT, the account's 2 while the session sets none (Frostlake's own
transports lay values out compact by default).

### A server in a test JVM

Port 0 - `http.port=0`, or `new DatabaseHttpServer(0)` - takes a free port, which `getPort()` reports, so servers in
parallel test forks never collide. A server can also serve the engine `jdbc:frostlake:direct:<name>` connections
share, so the Snowflake driver's connections and the direct ones read and write one database:

```java
EngineConfig config = new EngineConfig();
config.setProperty(EngineConfig.PROP_HTTP_PORT, "0");
DatabaseHttpServer server = new DatabaseHttpServer(config, DatabaseDriver.directEngine("mydb"));
server.start();
String url = "jdbc:snowflake://127.0.0.1:" + server.getPort() + "/?account=frostlake&ssl=off";
```

A server made this way runs no scheduler unless its configuration (or, for a served engine, the engine's) sets
`tasks.autostart=true`: dynamic tables refresh on their lag only then (see
[Scheduled work](#scheduled-work-dynamic-tables-tasks-and-alerts)).

Each session stays its own - its role, database and schema, and its transaction, which the other connections do not
read before COMMIT. Every request then runs alone on the engine, as a direct connection's statement does, and a
statement waiting for another session's table lock lets the other transport's statements run meanwhile; so does a
scheduled task's run or an alert's action that waits for one. `stop()` rolls
back what the server's sessions left open and leaves the engine to its direct connections.

`dev.frostlake.http.SnowflakeEndpoint` does all of that in one call - a free port of 127.0.0.1, plain HTTP, and the
URL:

```java
try (SnowflakeEndpoint endpoint = SnowflakeEndpoint.start("mydb")) {   // the engine of jdbc:frostlake:direct:mydb
    Connection connection = DriverManager.getConnection(endpoint.jdbcUrl(), "any", "any");
    ...
}
```

`jdbcUrl()` is `jdbc:snowflake://127.0.0.1:<port>/?account=frostlake&ssl=off&disablePlatformDetection=true`.
`start(EngineConfig)` runs an engine of its own on that configuration's settings instead, and `start(DatabaseEngine)`
serves any engine already running in the JVM. `close()` stops the server; a direct name's engine stays with its name.

### Without a socket

`dev.frostlake.http.SnowflakeDirectEndpoint` answers the same endpoints in process: a request handed over as its URI,
headers and body is answered as the server answers it, and no port is opened. `SnowflakeDirectEndpoint.direct("mydb")`
is the endpoint of the engine `jdbc:frostlake:direct:mydb` connections share - one per name, so every request of a
session reaches the session - and `SnowflakeDirectEndpoint.of(engine)` is a new one over any engine, which its caller
closes. `close()` ends the endpoint's sessions and leaves the engine running.

A Snowflake JDBC driver that can carry its requests through an HTTP transport (the `httpTransport` connection property
and the `net.snowflake.client.api.http.HttpTransport` interface) reaches an engine this way. The optional module
`dev.frostlake:frostlake-sf-transport` is that transport, registered for `ServiceLoader` under the name `frostlake`;
with it on the class path, a URL alone reaches the direct engine its host names:

```
jdbc:snowflake://mydb/?account=frostlake&httpTransport=frostlake&disablePlatformDetection=true
```

The host keeps its case, and nothing resolves or connects to it. The transport creates no engine: the engine must be
registered under the name first - by a `jdbc:frostlake:direct:mydb` connection, `DatabaseDriver.directEngine("mydb")` or
`DatabaseDriver.registerDirectEngine` - and a host no engine is registered under is refused at login, the message
naming the engines that are. `disablePlatformDetection=true` stops the driver from
probing cloud metadata addresses at login, which it does outside the transport. A transport made over one engine,
`new FrostlakeHttpTransport(engine)` passed in the connection properties under `httpTransport`, answers for that engine
whatever host the URL names.

No released Snowflake JDBC driver offers the HTTP transport yet, so the module is built only on request, against a
driver build that does: `mvn -Psf-transport -Dsnowflake.jdbc.transport.version=<version> install`. It is not published.

### HTTPS

`http.tls.port` opens an HTTPS listener beside the plain one, serving every endpoint the plain one serves, with the
key and the certificate of the keystore `http.tls.keystore` names (`http.tls.keystorePassword`,
`http.tls.keystoreType`, PKCS12 by default). The Snowflake driver then connects without `ssl=off`:

```
jdbc:snowflake://127.0.0.1:18443/?account=frostlake&disableOCSPChecks=true
```

The driver checks the certificate against the JVM's trust store (`-Djavax.net.ssl.trustStore=…`), and
`disableOCSPChecks=true` spares it the revocation check a self-made certificate cannot answer.

## Staged files

The stage functions hand out URLs that point at this server (`http.host`/`http.port`), and the server streams the
staged file at each of them without a session: it is unauthenticated by design. The account's own presigned URL is a
cloud-storage URL that needs no session either; for a file or scoped URL the account asks for a session and
redirects to its cloud storage. `GET` and `HEAD` are served; any other method answers `405`. A failure
answers as an object store does, `Content-Type: application/xml`,
`<Error><Code>…</Code><Message>…</Message></Error>`: `404 NoSuchKey` for a file, stage or path that is not there,
`403 AccessDenied` for an expired URL, `403 SignatureDoesNotMatch` for a token this process did not sign.

| Path | Made by | Valid |
| --- | --- | --- |
| `/presigned/<token>/<file name>` | `GET_PRESIGNED_URL` | until its expiry (3600 seconds by default) |
| `/api/files/<database>/<schema>/<stage>/<path>` | `BUILD_STAGE_FILE_URL`, and a directory table's `FILE_URL` | for as long as the stage exists: the names are read back from their percent-encoded SQL spelling and resolved when the URL is fetched |
| `/api/files/<query id>/<number>/<token>` | `BUILD_SCOPED_FILE_URL` | 24 hours |

A token is signed with a key the process draws at start-up, so a presigned or scoped URL does not outlive the
process that issued it. See the stage functions in `docs/functions.md`.

## What a request is held to

Nothing is authenticated, and a page open in a browser on the server's machine reaches whatever that machine
reaches. So before any handler runs, a request is refused for the three things only a browser's page gets wrong:

| check | refused as | rule |
|---|---|---|
| `Host` | `421` | A server bound to the loopback interface (the default, `http.host=localhost`) answers to `localhost`, `127.0.0.1`, `[::1]` and the configured `http.host`, with any port. Another name is one pointed at the machine from outside. A server bound to any other address checks no name. |
| `Origin` | `403` | A request that names an origin — every request a page sends across origins, and every `POST` — is served only for an origin listed in `http.cors.allowedOrigins`, or, where the server serves its own page (`http.ui.enabled`, see [web-ui.md](web-ui.md)), for the origin the request itself is sent to, where that is `localhost`, an IP address or the configured `http.host`. A request without the header is no page's: a driver, `curl`. |
| `Content-Type` | `415` | A body sent to `/api/execute`, `/api/sessions` or `/api/replication` has to be declared `application/json` (parameters such as `; charset=utf-8` allowed). |

A body is read at most to `http.maxRequestBytes` bytes (256 MiB by default; 0 sets no bound), as sent and, for a
`Content-Encoding: gzip` body - the Snowflake driver's - once unzipped, so a small body that unzips a thousandfold is
never held whole. A larger one is answered `413` before it is read whole and nothing of it runs: a body declared
longer is refused unread, and one sent in chunks stops being read at the bound. The 413 carries the reason
(`errorMessage`, or `message` on the Snowflake driver's endpoints); each driver reports it as the statement's failure.

Each refusal is `{"error": "…"}`. Every driver sends `application/json`, no `Origin` and the host it connects to,
so none of them is affected; a client that reaches a loopback server under another name sets `http.host` to it.

### Browser pages (CORS)

`http.cors.allowedOrigins` lists the origins whose pages may call the API, a comma apart
(`https://localhost:18443,https://sheets.example.com`); it is empty by default and takes no wildcard. For a listed
origin every answer carries `Access-Control-Allow-Origin: <that origin>` and `Vary: Origin`, and a preflight
`OPTIONS` is answered `204` with `Access-Control-Allow-Methods: GET, POST, PUT, DELETE`,
`Access-Control-Allow-Headers` (the headers the preflight asks for, `Content-Type` otherwise) and
`Access-Control-Max-Age: 600`. An `OPTIONS` without an origin is answered as any other verb an endpoint does not
serve.

### The server's own page

With `http.ui.enabled=true` the server serves the Workbench - object browser, worksheets, query history - at
`/ui/` ([web-ui.md](web-ui.md)): `GET /ui/` and the page's two files, `404` for any other name and for every
`/ui/` path on a server that does not have the property set.

## Transport

The server turns TCP no-delay on for its sockets (`sun.net.httpserver.nodelay=true`, unless the launcher set the
property itself). Without it a kept-alive connection waits on the client's delayed ACK for every response body —
about 40 ms a statement on Linux and macOS. The JDK reads the property once, when its HTTP server first loads, so
an application that creates another JDK `HttpServer` before embedding `DatabaseHttpServer` sets it at launch.
