# Frostlake scope decisions

Frostlake aims at Snowflake fidelity, so a Snowflake surface it refuses is normally a gap worth
closing. This file records the ones that are **deliberately** absent, and the ones whose support is
deliberately bounded, with the reason each decision rests on. A grammar or coverage sweep that
surfaces something listed here should read the entry rather than refile it as a gap.

Each entry says what was measured, on which account and when the wording matters, because a decision
made against an edition that lacks a feature is one to revisit when it becomes measurable.

## Indexes — not implemented, not recommended

Frostlake stores rows and scans them. There is no index structure anywhere in the engine and none is
planned: the project is a semantics emulator, not a storage engine, and every query feature is
expected to be correct without one. This is a standing architecture rule.

**SEARCH OPTIMIZATION is the boundary case, and it is in scope as METADATA ONLY.** Snowflake's
search access path is index-shaped, but the part users' SQL can observe is metadata: the DDL is
accepted, `SHOW TABLES` reports `search_optimization` / `search_optimization_progress` /
`search_optimization_bytes`, and `DESCRIBE SEARCH OPTIMIZATION ON <table>` lists the configured
expressions. Frostlake records and reports exactly that. Nothing in the executor learns about it —
no plan changes, no lookup structure, no measurable speed difference — so the rule above is intact.
Anything that would change how a query executes is out of scope.

## Which rows a plan's statistics are of

An account's planner settles conditions, reads aggregates and tags columns by what a table's rows hold - a column's
least and greatest value, whether it holds a NULL, how many rows there are - before it reads one, and decides by them
which correlated subqueries it can evaluate. Frostlake draws the same facts from the rows the relation reads:

- a table read AT or BEFORE a point: the rows it held there; inside a transaction: the rows the transaction sees;
- a dynamic table: the rows of its last refresh, for its row count and what its filters prove. Its columns carry no
  interval, so `SYSTEM$TYPEOF` tags them by their declared width;
- a column a masking policy answers for, attached or given by a tag, and a table, a view or a dynamic table behind a row
  access policy: nothing. Its tags are its declared widths, and a correlated subquery that only its values would have
  made answerable is refused. Only whether the rows the reader is handed hold a NULL is told, which costs a NOT IN
  in a select list one more read of the relation.

## CLUSTER BY — chunk statistics a filter skips by; statistics, not an index

A clustering key does two things in execution: a scan filtered on it skips the chunks of rows that cannot match,
and a dynamic table lays its rows out grouped by it for the reads filtered on it. These are the places where
`CLUSTER BY` changes how a query runs, and they change what the query costs: its rows and its refusals are those
of a scan that reads every row, and so is their order, with one exception named below. `storage.clustering=false`
restores that scan entirely.

**What is kept.** Rows are stored in chunks of 1,024 by position (a table's rows as each statement's snapshot
takes them; a dynamic table's as its refresh left them). For each chunk and each column the key names *as it is*
(`CLUSTER BY (tenant_id, LEFT(device_id, 4))` has statistics of `tenant_id` and none of the
expression) the engine keeps the least value, the greatest value, whether a row holds NULL and whether every row
holds the same value. They are drawn the first time a scan asks for them and belong to the chunk: a chunk never
changes, a write makes a new chunk in its place, and the new chunk's statistics are drawn anew. Nothing is saved,
nothing is invalidated by a clock.

**What a filter does with them.** A WHERE over one relation that *opens* with conjuncts comparing such a column
with literals, or with constants made of literals by casts, signs and sums - `=`, `<>`, `<`, `<=`, `>`, `>=`, `IN (…)`, `BETWEEN`, and their negations - is judged for each
chunk before its rows are read:

- a chunk that holds one value of the column: the filter's own evaluation of the chunk's first row answers for
  every row, whatever the column's type and the comparison's rules (a collation, a conversion, a VARIANT);
- a chunk of several values, all texts, all exact numbers, all dates or all timestamps with no zone and none NULL:
  by its least and greatest value, for `=`, `<`, `<=`, `>`, `>=` where the comparison orders its operands plainly
  (two uncollated texts, two exact numbers, two DATEs, two TIMESTAMP_NTZs: `d >= '2026-01-01'::DATE`, not
  `d >= '2026-01-01'`, which converts);
- any other chunk is read.

Conjuncts that can fault for no row may stand ahead of the one on the key: a column of BOOLEANs, `IS [NOT] NULL` of a
column, a comparison of columns and constants of one kind. `WHERE state = 'ACTIVE' AND tenant_id = 'x'` skips.

A chunk is skipped only where such a conjunct is FALSE for every row of it; the rows of every other chunk are
evaluated one by one as before. The filter of a common table expression or a derived table written
`SELECT … FROM t WHERE …` is reached, because that is its own scan.

The WHERE of an UPDATE or a DELETE of one table, and the conjuncts on the target that open a MERGE's `ON`, are judged
the same way over the target's rows. A filter over a view or a derived table reaches the chunks where every item of
its body is a plain column, renamed or not, and the body has no filter of its own; so it does through a view of such
views, a secure view included, and the rows of the chunks skipped are never projected.

**What it is not, and does not do.**

- It is not an index: no structure maps a value to rows or to positions, a chunk that may match is read whole,
  and a filter on a column that is not grouped in storage reads every chunk. The "Indexes" rule above stands.
- A conjunct on the key behind one that may fault - a function, a division, a conversion - does not count:
  `WHERE UPPER(state) = 'ACTIVE' AND tenant_id = 'x'` reads every row (written the other way round it skips). A row left unevaluated is one the filter answers FALSE having evaluated
  nothing but those comparisons - no function, subquery or faulting conversion is left out.
- A filter over a join, in a query's join `ON`, on an expression of the key, with `OR`, or reading a select alias is
  evaluated for every row, and so are the filters of `UPDATE … FROM` and `DELETE … USING`. A filter outside a view or a
  derived table that computes an item, filters, or selects a TIMESTAMP_LTZ or TIMESTAMP_TZ column is too.
- Inside an open transaction that has written the table, at a past point (`AT`, `BEFORE`), through a stream, under
  a masking or row access policy and over a table with virtual columns the rows are read whole.
- `SYSTEM$CLUSTERING_INFORMATION`, `SYSTEM$CLUSTERING_DEPTH` and EXPLAIN's `partitionsTotal` /
  `partitionsAssigned` answer what an account answers for a small table - one partition - and do not count these
  chunks: a chunk of 1,024 rows is not a micro-partition, and those answers were measured.
- A regular table's rows stay in the order they were written. The skipping helps where that order already groups
  the key (rows loaded tenant by tenant, a key that grows with time); nothing reorders a regular table.

**A dynamic table's rows, grouped.** A dynamic table whose key names a column as it is keeps, beside the rows
its last refresh left, the same rows laid out grouped by the first such column: the rows of one value together -
the values in the order in which the rows first show them, not sorted - and the rows of one value in the order the
refresh left them in. A read whose WHERE opens with a comparison of that column reads that list, so a value's rows
lie in few chunks and the others are skipped; `docs/dynamic-tables.md` says when the list is laid out and what it
costs. It is the table's rows in another order with each chunk's least and greatest value: nothing maps a value to
rows or to positions. A column that holds more than one value for every eight rows does not group them (grouping
would put every row in a group of its own), and the rows then stand as the refresh left them.

- What stays as it was: a read that is not filtered on that column (`SELECT * FROM t`, a filter on another
  column, a join, a filter with a LIMIT and nothing else) reads the rows in the order the refresh left; a read of
  ONE value of it (`WHERE k = 'x' …`) answers the same rows in the same order whichever list it read.
- **The exception**: a read filtered on that column over SEVERAL of its values with no ORDER BY (`WHERE k IN
  ('a', 'b')`, `WHERE k >= 'c'`) answers the same rows value by value where it read the grouped list, and in the
  refresh's order where it did not - while another reader was laying the list out, or on a thread that holds the
  engine alone. The order of such a read was never promised; it is no longer one order.
- A refresh of another dynamic table reads the table in the order its own refresh left, always.

## STORAGE LIFECYCLE AND PRIVACY POLICIES — metadata only

Both kinds are modelled as the account declares them: created (a storage lifecycle policy with its tags), listed,
HISTORY included, described, altered and dropped, attached — a storage lifecycle policy to a table ON the columns its
arguments read, a privacy policy to a table or a view with its entity key — and reported by POLICY_REFERENCES and
GET_DDL. Archival tiering and privacy budgets mean nothing to an in-memory engine, so neither kind changes what a
query does: no row is archived or expires, and no budget is charged. As with SEARCH OPTIMIZATION, the observable
surface is the metadata, and that is what Frostlake records and reports.
A privacy policy takes APPLY and OWNERSHIP (`GRANT APPLY ON PRIVACY POLICY`), and is set on a table or a view by a
role that holds APPLY on the policy or its ownership, or by an account administrator.

## DBT PROJECT — never created

Frostlake does not run dbt. CREATE DBT PROJECT judges where the project's files are read from as the account does —
a FROM is wanted, its text must name a stage, the stage must be there, and a dbt_project.yml must be at the place
named — and then refuses the project as an unsupported feature, since making one means compiling it with dbt.
SHOW DBT PROJECTS lists none, and every statement that names a project finds nothing.

## INTERVAL AS A DATA TYPE — a decision that was REVERSED; the type is implemented

This entry is kept because the decision it records was undone, and the reasoning behind it is quoted
in places this file does not reach. Nothing here is out of scope any more.

An interval is a value with its own types: `IntervalDayTimeType` and `IntervalYearMonthType`, each
carrying an `IntervalQualifier` — the unit at each end with its own precision (`DAY(9) TO SECOND(9)`,
`YEAR TO MONTH`). Two expressions produce one, and a bare interval projects:

    timestamp - timestamp        ->  INTERVAL DAY(9) TO SECOND(9)
    timestamp_ltz - timestamp_ntz
    SELECT INTERVAL '1' DAY      ->  INTERVAL DAY(9)

A column definition and a cast target spell the type themselves — `CREATE TABLE t (iv INTERVAL DAY(3) TO
SECOND(3))`, `'1 02'::INTERVAL DAY TO HOUR` — with the leading and fractional digits kept on the type, and a
text or an interval of the same family converts into it (a cast also reads an exact number as a count of a
one-field type's field, while a range of fields, and any column write, refuse a number); RESULT_SCAN refuses a result
holding one, except as a bare `SELECT *`, as the account does.

The in-string spelling is still refused standalone — `SELECT INTERVAL '1 day'` is *interval literal is
not supported in this form*, as on the account, where such an interval is only ever an OPERAND of
temporal arithmetic. `CAST('1 day' AS INTERVAL)` remains a syntax error.

What overturned the decision was the reason it rested on: that no client could receive an interval,
because the account's own JDBC driver refuses an interval column with *Feature unsupported: data type:
50006*. That
refusal holds only with JSON results, which is what the live-comparison harness forces. With the
driver's default ARROW results it reads one — a day-time interval as BigDecimal nanoseconds (a Duration
for SECOND), a year-month interval as a Period — so the values do cross a connection after all, and
Frostlake's driver reads them the same way. The wire form is in
[http-api.md](http-api.md#intervals).

What was true all along, and still is, is the arithmetic itself, which is the part users write: a
temporal shifted by an interval computes and TYPES correctly. With the quoted-string form the line falls at the
day rather than the month — a whole-day unit (year, month, day) leaves a DATE a DATE, while a sub-day unit (hour,
minute, second) promotes it to TIMESTAMP_NTZ, exactly as the account does; a unit-suffixed interval splits by family
instead — a year-month one keeps a DATE, a day-time one (`INTERVAL '1' DAY` included) makes it a TIMESTAMP_NTZ(9).

## HTTP AUTHENTICATION — none by default; the server binds loopback and is exposed deliberately

`http.authentication=password` turns a sign-in on ([http-api.md](http-api.md), "Authentication"): a session then
opens only for a user of the catalog who gives their password, and runs as that user. What follows describes the
default, `none`.

`host.lockdown=true` ([http-api.md](http-api.md), "Host lockdown") refuses what gives a statement the server's own
reach of its host - Java, Scala and Python handlers, `PUT` and `GET`, local stage URLs. Without it, whoever can
issue SQL can act as the server's operating-system user.

SECRETS ON DISK: a user's password is kept as a salted hash, never as written. A `SECRET`'s value in a snapshot
and the statements that set a secret, a password or a stage's credentials in the write-ahead log are written as
they are unless `secrets.keyFile` names a key file, which encrypts them (see `frostlake.properties.example`).

By default the HTTP server authenticates nothing. `POST /api/execute`, `GET /api/health` and the `/api/sessions` endpoints ([http-api.md](http-api.md))
check no credential, token or origin, so anything that can reach the port can run arbitrary SQL —
including DDL and the file-reading COPY paths.

That is the intended shape for what Frostlake is: an engine you run beside your tests, holding data you
generated for those tests, for as long as they take. Authentication would add a wire contract to every
one of the seven drivers and the ODBC driver for a threat model that a local test engine does not have.

WHAT MAKES IT SAFE IS THE BIND, and it is already the default: `http.host` is `localhost`, so the server
listens on loopback and is unreachable from another machine unless someone changes it. Exposing it is a
deliberate act rather than an accident — set `http.host=0.0.0.0` and you have chosen to serve an
unauthenticated engine to your network.

TWO PLACES DO CHOOSE THAT, and both are documented where they are used rather than only here:
- the Docker image's entrypoint sets `http.host=0.0.0.0`, because a container must bind all interfaces
  to be reachable at all;
- `compose.yaml` publishes the port on the loopback interface (`127.0.0.1:18082:18082`) so the container
  default matches the engine default. Removing that prefix publishes it to every host interface.

If Frostlake ever needs to hold data worth protecting, this entry is the thing to revisit — not as a
missing feature, but as a change of what the project is for.

## INFORMATION_SCHEMA — answered, enumerated, and its views' columns listed

A database's INFORMATION_SCHEMA is a schema full of views, and Frostlake models all 62 of them as real
catalog objects: they are listed, they carry live's own metadata (owned by nobody, and the schema's fixed
comment), and the container-scoped listings tally exactly —

    SHOW VIEWS IN SCHEMA <db>.INFORMATION_SCHEMA   62      the account's own count
    SHOW VIEWS IN DATABASE <db>                    62 + your views
    SHOW OBJECTS IN DATABASE <db>                  62 + your tables and views
    SHOW TABLES IN DATABASE <db>                   your tables only — none of the 62 is a table

THEIR COLUMNS ARE THE ACCOUNT'S OWN, NOT INVENTED. The views' column lists are read from the account's own
description of them, `metadata/information-schema-columns.tsv` (what DESCRIBE VIEW answers there, in its
order), the file DESCRIBE reads too. `SHOW COLUMNS` lists them as `VIEW_COLUMN` rows with their descriptions,
and INFORMATION_SCHEMA.COLUMNS under TABLE_SCHEMA 'INFORMATION_SCHEMA', each with its type and nullability:
918 columns over the 63 views the file holds, as the account lists them.

    SHOW COLUMNS IN DATABASE <db>     the 918, and your tables' and views' columns

Sixteen of the views are genuinely answered — querying INFORMATION_SCHEMA.TABLES, .COLUMNS, .VIEWS,
.SCHEMATA and the rest returns real rows — and the others exist as names; their columns describe what they
would answer. Tests that walk a database or the account may count the 918 among a container's columns.

WHAT THE ANSWERED VIEWS LIST IS WHAT THE ROLE REACHES. Every role reads the views - they need no grant, and
none can be granted on one - and TABLES, COLUMNS, VIEWS, TABLE_CONSTRAINTS, REFERENTIAL_CONSTRAINTS, FUNCTIONS,
PROCEDURES, SEQUENCES, STAGES, FILE_FORMATS and SCHEMATA list only the objects the statement's rights own or
hold a privilege on, in the schemas and the database those rights were granted into. No role is exempt:
ACCOUNTADMIN does not see a table that another role owns and it was granted nothing on. Inside a stored
procedure that runs with owner's rights the rights are the owner's. The SHOW commands are not filtered this
way: they list every object, as the account's do.

A STATEMENT KNOWS THE OBJECTS ITS ROLE HOLDS A PRIVILEGE ON. One that names a table, a view, a sequence, a stage, a
routine or another object of a schema on which the role holds no privilege at all is refused as if it were not
there, in the words it has for a missing one; with some other privilege held, the refusal names the one it lacks.
Owning the schema or holding MANAGE GRANTS shows nothing more. ACCOUNTADMIN knows every object, and tags, network
rules, schemas and databases are known to whoever reaches them. A view, a procedure with owner's rights, a task, a
dynamic table's refresh and a column's DEFAULT read with the rights of their owner. The name of an object the role does
not know is taken all the same: a CREATE or a rename that would use it is refused, with OR REPLACE and IF NOT EXISTS too.
A role that decides every grant, or owns the object's managed access schema, grants on objects it does not know.

## A Python handler catching a refused statement under a JavaScript procedure — a known limit with `-ea`

The JavaScript and the Python runtimes are separate GraalVM polyglot engines: JavaScript builds a context per
call on its own engine, and Python keeps one context per thread on another. When a Python handler runs under a
JavaScript procedure's `snowflake.execute` and CATCHES a statement the engine refused, the second and later such
calls fail on the polyglot runtime's own context-sharing check — but only where JVM assertions are enabled for
GraalVM's classes, as surefire's default `-ea` enables them in a test JVM. Without those assertions every such
call answers. Every other mix answers with them too: a Python handler that answers, raises, lets a refused
statement escape or catches a pure-Python exception, and a JavaScript handler under a Python one.

Evaluating both languages in one polyglot context, or a nested Python evaluation on a thread of its own with the
session's state carried over, would lift it; neither is done, since both reach deep into how a routine runs.

## Python routines share interpreters — module state can cross them, by design

A statement that runs Python holds one interpreter (a GraalPy context, or a CPython worker process with
`python.runtime`) from its first Python call to its end, taken from those the JVM keeps (`python.maxInterpreters`)
and let go for a later statement, on any thread, as it ends. Every engine and every routine the statement runs
uses that interpreter. A routine's own names never reach another:
each call starts with an empty module namespace. When an outermost statement ends, the runtime puts back what
the interpreter shares between calls: the built-in names, the environment, the working directory, the decimal
context, `sys.path`, `sys.meta_path`, `sys.path_hooks`, the importer cache, the recursion limit, its own modules
and classes, and the members a routine replaced or deleted on the standard-library modules imported by then.

On GraalPy the working directory a routine's `os.chdir` moves is its own thread's, its Python threads' and its child
processes', and the JVM's stays. That takes Linux and leave to call `unshare`, which a container's default seccomp profile
withholds: without them the whole JVM moves until the statement ends. A CPython worker moves its own process.

Some state is not put back, and the routines of a later statement given that interpreter see it, whichever engine
runs them:

- a member a routine **adds** to a module (`json.SECRET = 1` after `import json`), and any change to a module
  first imported after the runtime started, such as a package's;
- state a module keeps **inside its objects**: `random.seed(…)`, a `logging` handler, a `functools.lru_cache`'s
  entries, a package's own caches and registries;
- within **one statement**, all of the above and the built-in names too: the routines of `SELECT tamper(),
  peek()` see a built-in that `tamper` added.

On the account, no routine's state reaches another. Each way of closing the gap costs too much. Importing modules
again per statement is ruled out because numpy and pandas cannot be imported twice in one interpreter. Comparing
every module's members on every call is too slow. An interpreter per engine takes over a second to build and its
own memory per thread, and it still leaves the within-engine cases. An interpreter per statement pays that build on
every Python statement. So the one shared interpreter is kept. A handler that needs a clean module should not
change shared modules, or should put back what it changed before it returns.

## Task notification and run properties — kept and shown, not acted on

A task's SUCCESS_INTEGRATION and ERROR_INTEGRATION are kept and shown, but no notification is sent: no message
service stands behind an integration here. OVERLAP_POLICY is kept and read back, but a task graph runs to its end
before the next run starts, so no run overlaps another. USER_TASK_TIMEOUT_MS is kept and shown and not enforced: a
task's statement runs to completion.

## Database replication — between Frostlake accounts

`ALTER DATABASE … ENABLE | DISABLE REPLICATION TO ACCOUNTS`, `CREATE DATABASE … AS REPLICA OF`, `ALTER DATABASE …
REFRESH` and `SHOW REPLICATION DATABASES` work between Frostlake accounts, engines of one process or servers that reach each other over HTTP, and a
secondary database is read-only and kept by snapshots and the write-ahead log: [replication.md](replication.md)
has the statements, how an account finds another, and the rules. Not built: replication with a Snowflake account
(the protocol between servers is Frostlake's own), failover (`ENABLE FAILOVER` keeps its
accounts, `ALTER DATABASE … PRIMARY` is refused), the organization's `SYSTEM$GLOBAL_ACCOUNT_SET_PARAMETER`, the
refresh and usage history functions, and rows of `SHOW REPLICATION ACCOUNTS`. A secondary database whose primary's
account no peer is known for is declared and never refreshed, unless `replication.unknownAccounts=refuse` refuses
it.

## Resource monitors, shares, listings, failover and replication groups, connections and external tables — declared, never acted on

`CREATE | ALTER | DROP RESOURCE MONITOR`, `CREATE | ALTER | DROP | DESCRIBE SHARE`, `CREATE | ALTER | DROP FAILOVER
GROUP`, `CREATE | ALTER | DROP REPLICATION GROUP`, `CREATE | ALTER | DROP CONNECTION` (and `COMMENT ON CONNECTION`),
and `CREATE | ALTER | DROP | DESCRIBE EXTERNAL TABLE` run, so that
infrastructure tooling (the Snowflake Terraform provider among it) can manage these objects against the engine,
and `SHOW RESOURCE MONITORS`, `SHOW SHARES`, `SHOW FAILOVER GROUPS`, `SHOW REPLICATION GROUPS` (both kinds of group),
`SHOW CONNECTIONS`, `SHOW DATABASES | SHARES IN FAILOVER | REPLICATION GROUP` and `SHOW
EXTERNAL TABLES` list what was declared. Nothing stands behind them:

- a **resource monitor** keeps its quota, frequency, start and end, notified users and triggers; no credit is
  metered, so `used_credits` stays `0.00` and no trigger ever notifies or suspends;
- a **share** keeps its comment, its tags, the accounts it was given and the privileges granted to it, which
  `SHOW GRANTS TO SHARE` and `DESCRIBE SHARE` list; no account reads through it. `CREATE DATABASE … FROM SHARE`
  declares the read-only database of another account's share, which holds nothing;
- an **external listing** keeps its manifest, a draft beside the published one, its share and its state. One that
  targets accounts is published and unpublished as told; one of the marketplace stays a draft, as nobody reviews it.
  Organization listings, application packages, a manifest on a stage, versions and grants on a listing are not read;
- a **failover group** keeps its object types, allowed databases, shares, integration types and accounts and its
  schedule; nothing is replicated, refreshed or failed over, and `REFRESH`, `PRIMARY`, `SUSPEND` and `RESUME` change
  nothing. A **replication group** is kept the same way, with the type REPLICATION; the two kinds share the
  account's group names, and each statement acts only on a group of the kind it names;
- a **connection** keeps its comment, the primary a secondary was declared a replica of, and the accounts failover
  was enabled to; no client is redirected, and `PRIMARY` only makes the connection its own primary;
- an **external table** is a table of `VALUE` and its declared columns over an external stage, with its location
  and file format kept for the listing. **No file is read through it**: a query over it answers no rows, and a
  refresh finds nothing. Its FILE_FORMAT list, partition columns and COPY GRANTS are judged as an account judges
  them.

A snapshot keeps these objects as they were declared, and a write-ahead log replays the statements that made
them. The statements follow Snowflake's documentation; an account's answers for them were
not measured, apart from the refusals of a malformed `CREATE EXTERNAL TABLE` and how the replication group and
connection statements are read.

## Interactive warehouses, interactive tables and externally managed Iceberg tables — what is recorded and what runs

The three follow Snowflake's documentation; no account's answers for them were measured, so every refusal below is
in the engine's own words.

- an **interactive warehouse** (`CREATE [OR REPLACE] INTERACTIVE WAREHOUSE`) keeps its size, cluster counts,
  suspension settings, resource monitor, comment, tags and parameters, the tables attached to it (`TABLES (…)`,
  `ALTER WAREHOUSE … ADD | DROP TABLES (…)`) and its fallback warehouse (`FALLBACK_WAREHOUSE`). `SHOW WAREHOUSES`
  reports the type `INTERACTIVE` and the attached tables, `SHOW PARAMETERS … FOR WAREHOUSE` the fallback warehouse
  and the statement timeout of five seconds. **There is no compute behind it**: no table is warmed, and a session
  standing in one reads tables of every kind as it does in any warehouse. The timeout is enforced: a statement that
  outlives the warehouse's `STATEMENT_TIMEOUT_IN_SECONDS` (five at most) is cancelled, unless a fallback warehouse
  takes it over - one that is set, runs or resumes by itself, and that the role may use. An account runs the statement
  again there; here it goes on, held to the fallback warehouse's own timeout. On a machine that needs longer,
  `interactiveWarehouse.statementTimeout=report` in `frostlake.properties` cancels nothing. What the documentation rules out is refused: the properties such a
  warehouse does not take (`WAREHOUSE_TYPE`, `SCALING_POLICY`, the query acceleration pair, `GENERATION`,
  `RESOURCE_CONSTRAINT`, the two largest sizes), an `AUTO_SUSPEND` under 3600 seconds, a resize while it runs, more
  than a hundred tables, a table that is not there, and CALL and the flow operator `->>` in a session standing in
  one. A table of any kind, a dynamic table and a materialized view may be attached; a view may not. MANAGE ATTACHED
  TABLES or MODIFY on the warehouse attaches and detaches.
- an **interactive table** (`CREATE [OR REPLACE] INTERACTIVE TABLE … CLUSTER BY (…) AS <query>`) is stored as an
  ordinary table and keeps its kind: `SHOW INTERACTIVE TABLES` lists it, and of the statements that change rows only
  `INSERT OVERWRITE` writes it. A stream on one, a dynamic table over one and ALTER TABLE … ADD | DROP COLUMN are
  refused. One created with `TARGET_LAG = '<time>' WAREHOUSE = <warehouse>` (and `INITIALIZATION_WAREHOUSE`)
  **refreshes itself**, as a dynamic table does ([dynamic-tables.md](dynamic-tables.md)): when it is created, on its
  lag, and by `ALTER INTERACTIVE TABLE … REFRESH`; `SUSPEND` and `RESUME` stop and start its schedule. It is listed by
  `SHOW INTERACTIVE TABLES` and not by `SHOW DYNAMIC TABLES`. The warehouses are recorded and compute nothing. Such a
  table keeps no row access, aggregation, join, privacy or storage lifecycle policy: a CREATE that writes one is
  refused as an unsupported feature.
- an **interactive materialized view** (`CREATE [SECURE] INTERACTIVE MATERIALIZED VIEW`) reads one interactive table,
  and no standard materialized view does.
- an **Iceberg table an external catalog manages** (`CREATE ICEBERG TABLE … CATALOG = '<catalog integration>'` with
  `CATALOG_TABLE_NAME`, `METADATA_FILE_PATH` or `BASE_LOCATION` and no column list) is recorded with the volume, the
  catalog, and what names it there, and listed by `SHOW ICEBERG TABLES` as `UNMANAGED`. **The engine reads no
  catalog and no file outside**: the table has no column here, `DESCRIBE` answers no rows, and every statement that
  would read or write its rows or needs its columns — a query, `CREATE VIEW` over it, DML, a clone, a stream — is
  refused as an unsupported feature rather than answered with no rows. `ALTER ICEBERG TABLE … REFRESH` is taken and changes
  nothing.

## Semantic views — defined, listed and queried through SEMANTIC_VIEW( … )

A semantic view is created, altered, described, granted and queried: `SELECT * FROM SEMANTIC_VIEW(v DIMENSIONS …
METRICS … WHERE …)`. A metric's table is joined, `LEFT OUTER`, to the tables of the asked dimensions from foreign key
to referenced key, so a metric is asked by dimensions of its own table or of one it references, directly or through
others. Metrics of several tables are aggregated apart and put together by the dimensions, a value only one of them has
kept with NULL for the other. How an account joins them and words its refusals was not measured.

Not read: a plain `SELECT … FROM v` with `AGG(…)`, window function metrics, subqueries inside the clause, `SHOW
SEMANTIC DIMENSIONS FOR METRIC`, and two tables related in more than one way. The functions a query's own expressions
call are resolved in the view's schema, with its owner's rights, as the view's are.

## Object kinds that are listed but not modelled — the listing answers its columns and no rows

A client that walks an account's metadata issues SHOW commands for kinds Frostlake has no object of:
applications and application packages, indexes, snapshots, Git repositories, DBT projects,
external and data metric functions, replication accounts, and delegated authorizations. None of these can be
created here, and none is planned for its own sake: they are account
administration, sharing, replication and ingestion surfaces with nothing behind them in an in-memory engine.

Their listings are in scope all the same, **as shapes**: each `SHOW <KIND>` answers the columns a real account
declares for it — names, order and types — and no rows, and reads the scopes and modifiers the account's own
grammar reads for that kind (`executor/commands/UnmodelledListing`, `UnmodelledListings`). A scope is still
judged: a schema or a database that does not exist is refused as the account refuses it, kind by kind. So
metadata tooling runs unchanged, and a refusal still means the statement is wrong rather than unsupported.

Three listings of the same family do answer rows, because the engine has something to say: `SHOW EXPORTED KEYS`
(the foreign keys that reference a table, read from the referenced side), `SHOW GRANTS ON ACCOUNT` (the
privileges granted on the account in this engine — the grants an account's built-in roles hold from the start
are not seeded) and `SHOW REGIONS` (the public list of regions, transcribed from an account; any scope is
refused, as there, and `IN DATA EXCHANGE` is not read).

Adding CREATE for one of these kinds is a separate decision, to be made when a use case needs the object rather
than its listing.

## Virtual columns — computed when the row is written, not when it is read

The account computes a virtual column (`b INT AS (a + 1)`) from its expression whenever a query reads the column.
Frostlake computes it once, when the row is written, and stores the value with the row. The writes that compute it
are INSERT, UPDATE, MERGE, a CTAS over a typed column list, COPY, and ALTER TABLE … ADD COLUMN for the rows already
there (`executor/VirtualColumns`). The expression may read only its row and may call no function whose answer moves,
so a write and a read give the same value, and every read path stays as it is: scans, joins, streams, clones, time
travel and persistence.

Two cases still differ. A row fault in the expression, such as `1 / a` over a zero, refuses the statement that
writes the row, where the account refuses only a query that reads the column. A value that depends on a session
parameter, such as a TIMESTAMP_LTZ rendered as text, follows the writing session's setting.

## Correlated subqueries — the shapes an account answers by default, any shape by a setting

An account plans a correlated subquery as a join and refuses a shape it cannot turn into one. Accounts differ in how
many they answer, so `query.correlatedSubqueries` in `frostlake.properties` chooses:

| | `restricted` (default) | `any` |
|---|---|---|
| a value's subquery that aggregates the rows its filter picks, `(SELECT f.w)`, EXISTS, IN, ANY, ALL | answered | answered |
| a value's subquery with no aggregate, or with GROUP BY, LIMIT, DISTINCT or UNION ALL; an aggregate whose argument reads the outer row; EXISTS with LIMIT; an EXISTS or IN testing an outer value for NULL, as a value, in a JOIN's ON or in a SET | `Unsupported subquery type cannot be evaluated at line L, position P` | computed for each outer row; a second row is `SUBQUERY EXECUTION ERROR: Produced more than one row` |
| a subquery inside a LATERAL query that reads the row to the lateral's left itself | `Unsupported subquery type cannot be evaluated` | computed for each row |
| LEFT or FULL JOIN LATERAL of a subquery, no ON | drops the rows to its left the subquery answers none for | keeps them, null-extended |

SQL written for accounts in general should run under `restricted`; what it answers, `any` answers alike, but for the
lateral joins. Any other value stops the engine from starting. The setting is each engine's own: two engines of one
process may differ, and views, functions, procedures and prepared statements are judged by the engine that runs them.

An engine started on a state another setting saved reads all of it. Tables and dynamic tables keep their rows and
views their definitions; reading a view whose query `restricted` refuses gives that refusal, and so does refreshing
such a dynamic table, whose last rows stay readable. The write-ahead log keeps the setting each statement was judged
by and replays it so, whatever the engine is set to since.

## Related

- [functions.md](functions.md) — the catalog of supported functions, including the function families
  that are out of scope and why.
- [operators.md](operators.md) — the operator counterpart.
