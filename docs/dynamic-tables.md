# Dynamic tables: how a refresh runs

A dynamic table holds the rows its query answered at its last refresh. A refresh - `ALTER DYNAMIC TABLE … REFRESH`,
the scheduler's sweep for a table whose target lag has passed, or the one a `CREATE` runs - brings them up to date.
What a refresh answers, what `DYNAMIC_TABLE_REFRESH_HISTORY` records and what a stream on the table reads are the
same whichever way the refresh takes; the ways differ in what they cost.

An interactive table created with a TARGET_LAG is a dynamic table here in all that follows, but for one thing: `ALTER
INTERACTIVE TABLE … REFRESH` sent for itself holds the engine alone from its look to its publication.

## The three steps

1. **Look.** Did anything the table reads change, and which way does the refresh take? Nothing is computed.
2. **Compute.** The rows the table will hold, what that changes in the rows it holds (inserted, copied and deleted
   rows, micro-partitions added and removed), and the micro-partition of each row. This reads the table's last
   refresh and its inputs' rows and changes nothing.
3. **Publish.** The computed rows are put in place, the refresh is kept for reads at a past point and written to
   the refresh history, a stream on the table takes the change.

### What a refresh holds of the engine

A refresh **by the change of its input** (below) holds the engine alone for its look and for its publication, and
holds nothing while it computes:

1. **Look**, holding the engine alone. Beside what every look finds, it takes what the computation will read: the
   input's rows as they stand (lists that never change - the *cut*), the table's last refresh, what the table kept
   for it, the input's columns, and the micro-partitions of every input. What costs with a table's size is left
   to the computation: where the input is a dynamic table that refreshed more than once since, the two lists of
   its rows are compared there. The refresh *starts* here, and the
   table's data will be *as of* here: `REFRESH_START_TIME` and `DATA_TIMESTAMP` of its history row are the moment
   of the look.
2. **Compute**, holding nothing. Other sessions' queries, DML and DDL run. The computation reads only what the
   look took; a read of any table's rows as they stand would be of another moment, so it is refused and the
   refresh computed again holding the engine. Rows written to the input meanwhile are not of this refresh.
3. **Publish**, holding the engine alone again. First the refresh makes sure that what it computed from still
   stands (next list). Then the rows are put in place in one step - a query reads the refresh before or this one,
   never a part - the history row is written (`REFRESH_END_TIME` is now) and a stream on the table takes the
   change. The next refresh starts from the cut: what the input took since is what it finds changed.

A computation is **discarded**, and the refresh looked at again, where at the publication

- another refresh of the table was published meanwhile (a refresh that meets a computation in flight waits for it
  holding nothing and then usually finds nothing new; one that cannot wait - it runs in an open transaction -
  refreshes the table itself);
- the table was dropped, replaced, moved or swapped: the statement finds the table again by its name, as a
  statement sent after that change would, and is refused where there is none;
- a table its query reads was replaced, or a column of it or a view's text changed (what the unchanged refresh
  calls the query's definitions), or the query no longer reads the relation it read;
- the session's parameters are no longer the ones computed under, or the refresh may no longer read an input;
- the table was suspended and the refresh is the schedule's: nothing is published and nothing recorded, as for a
  table the sweep finds suspended; a later round takes it once it is resumed. (A manual refresh of a suspended
  table is published, as before.)

`TRUNCATE`, `INSERT OVERWRITE`, an update, a delete, a commit or a rollback of the input meanwhile discard nothing:
the refresh is of the cut, and the next one finds the change. A setting of the table (`TARGET_LAG`, `WAREHOUSE`,
a comment) discards nothing either; the history row carries the setting in force when the refresh is published.

A refresh computes with the engine let go at most twice; after two discarded computations it computes holding the
engine, so it always ends. A discarded computation leaves no row in `DYNAMIC_TABLE_REFRESH_HISTORY`: the row is
written by the refresh that is published, with the start of *its* look.

In a chain, `ALTER DYNAMIC TABLE b REFRESH` refreshes the tables `b` reads first, each with its own look, cut and
publication. A table that is read may let the engine go only where every table after it in the statement reads
one relation alone (the two shapes below): then each table is of the refresh of the one table it reads. A table
read by a join or any other query is refreshed holding the engine, so that everything that query reads is of one
moment. A table refreshed after the statement has let the engine go has the moment of its own look as its data
timestamp, not the statement's instant.

Everything else holds the engine alone from its look to its publication, as before:

- a refresh by the whole query: a first refresh, `REFRESH_MODE = FULL`, a join, an aggregate, a view; the refresh
  after `TRUNCATE` or `INSERT OVERWRITE`, after a restart from a saved state, after a definition changed;
- a refresh that finds nothing changed (it reads nothing);
- a refresh in a session's open transaction (it reads the transaction's changes), inside a block or a procedure
  that takes its locks statement by statement, inside a task's scheduled run, and the first refresh `CREATE
  DYNAMIC TABLE` runs;
- on an engine that keeps a **write-ahead log** (`durability.walEnabled=true`), a refresh a block, a procedure, a
  task's body or a request of several statements runs: the log holds the statement that carries it, whose replay
  computes the refresh again from the rows committed up to there, so it must have computed from exactly those
  ("With the write-ahead log", below, has the refreshes that are logged for themselves);
- every refresh on an engine nothing serves requests beside (statements sent to an embedded engine one at a time);
- every refresh with `dynamicTables.refreshBesideRequests=false`.

With `dynamicTables.verifyDelta=true` a refresh computed with the engine let go is checked against the whole query
holding the engine, which answers from the rows as they stand: where the input was written since the look the
computation is discarded and the refresh computed and checked holding the engine.

A state saved while a refresh computes (`persistence.enabled`, `checkpointStateTo`) holds the table as the refresh
before left it: a computation is no state until it is published.

### With `concurrency.parallelWrites=true`

Where sessions compute their statements beside each other, and the engine keeps neither a write-ahead log nor a
snapshot directory, a refresh sent for itself - `ALTER DYNAMIC TABLE … REFRESH` as a request of its own, from an
autocommit session with no open transaction - and every refresh of the schedule **share the engine**: no session's
statement waits for one to begin, and one waits for no query to end unless that query holds what it writes.

| Step | What the refresh holds |
|---|---|
| its turn | One refresh of a table looks, computes and publishes at a time among those that share the engine; another waits for it holding nothing, then looks at what it left. |
| the look | The data, shared, and shared the rows of each table and dynamic table it reads, from its first read of each to the end of the look: no statement is part-way through applying to any of them, and the cut is of one moment. |
| the computation | Nothing, the engine neither. |
| the publication | The data, shared, and **alone the rows of the dynamic table and of the streams on it** - what a DML statement holds for the table it writes. The rules above that discard a computation are checked holding them. |

A refresh that finds nothing new (`NO_DATA`) looks and publishes the same way. A refresh by the whole query, one
that reinitializes the table, the refresh of a table that reads more than one relation together with the tables
it reads, a third try after two discarded computations, and a refresh checked with `dynamicTables.verifyDelta`
share the engine too, and hold **all of the data alone** from their look to their publication, as a statement
that holds the data alone does: statements that write wait, and queries that read without holding the data run on.

A reader never sees a refresh in part: a query that holds the data shares the dynamic table's rows from its first
read of it, so it and a publication wait for each other; a query that reads without holding the data finds, once
it has its rows, that a refresh was published since its first read of the table - or was being published then -
and reads again. The same holds for a read at a point, a read of the table's changes, a stream on the table and
`SHOW DYNAMIC TABLES`.

A refresh inside a block, a procedure, a task's run, a request of several statements or an open transaction, and
the first refresh of `CREATE DYNAMIC TABLE`, run under what their statement holds, as described above; they do
not wait for a table's turn, and a computation they overtake is discarded.

A query of a dynamic table reads the rows of its last refresh and nothing of the tables beneath it: the table's query
is planned for its columns alone. A write to a base table therefore does not concern it; it runs again - the second
time holding the data - where the dynamic table is refreshed while it runs. The exception is a table whose query is
answered only because of what the base tables hold (a `GENERATOR` bound that counts one, some correlated subqueries),
or that holds a recursive CTE: planning it reads them.

## The three ways

| Way | When | Cost |
|---|---|---|
| **Unchanged** | No input changed since the last refresh, and the query's answer depends on nothing else (or the table refreshes in `FULL`). | Nothing is read and no row is compared, whatever the table holds. `NO_DATA`. |
| **By change** | An input changed, and the table follows the rule below. | The rows that changed and, for a keyed query, the other rows of their keys. |
| **Whole query** | Everything else. | The table's query over its whole input, and a comparison of every row with the rows held. |

### Which tables refresh by change

A table refreshes by the change of its input when it does not refresh in `FULL`, its query answers the same rows
for the same input rows (no clock, session, sequence, stream, stage, user-defined function, policy - the rule of
the unchanged refresh), and the query is one block of one of two shapes:

- **Rows of one relation**
  `SELECT items FROM relation [, LATERAL FLATTEN(…) …] [WHERE condition]`
  Each row of the relation answers no, one or several rows of the table whatever the other rows hold. The relation
  is a stored table or a dynamic table. `TABLE(FLATTEN(…))` is read as `LATERAL FLATTEN(…)`.
- **The first row of each key**
  `SELECT items FROM table [WHERE condition] QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY columns ORDER BY keys)`
  (or `ROW_NUMBER() OVER (…) = 1`). The rows of one key answer at most one row whatever the other keys hold. The
  relation is a stored table, and each `PARTITION BY` key is a column of it.

In both, the relation stands first in `FROM` and is read whole, as it is now (no time travel, sample, pivot); every
item, condition and window key is computed from its row alone (no subquery, no aggregate, no other window, no star
inside an expression); no column of the relation has a collation; and neither the `WHERE` nor the `QUALIFY` reads a
select item computed from the row - a word of the condition that is a select item's alias counts as reading it,
unless the item is a column of the relation under its own name.

Everything else reads its whole query: a join, a second relation that is no `FLATTEN`, a grouping, an aggregate,
`DISTINCT`, `TOP`, `ORDER BY`, `LIMIT`, a set operation, a common table expression, a view, `QUALIFY … <= n`, `RANK`,
a window without `PARTITION BY` or `ORDER BY`.

A table that follows the rule still reads its whole query at a refresh where

- it is the table's first refresh, or the table is reinitialized;
- the engine has started again since the last refresh (what the refresh follows is kept in memory; an engine
  recovered from its write-ahead log follows the change at once where the log holds the table's last refresh and
  the place its inputs stood at - see "With the write-ahead log");
- a view or a table's column list the query reads changed, or the input was replaced;
- the input held no row at the last refresh, or no row it held then is left (`TRUNCATE`, `INSERT OVERWRITE`);
- the refresh runs under other session parameters than the last one (a time zone, an output format: values the
  earlier refresh computed would read otherwise now; a parameter only a client reads does not count);
- the session's open transaction holds changes of the input;
- the role the refresh runs under may no longer read an input;
- the refresh of a dynamic table it reads, as the last refresh read it, is no longer kept.

### What a refresh by change does

For a table as input, the storage keeps the rows as lists that never change and share their unchanged parts from
one write to the next, each row with an identity it keeps for life. The dynamic table keeps the lists its last
refresh read - references, no copy of a row - and the refresh walks the two states from the first position they do
not share: a row only in the earlier one went, a row only in the later one came, a row rewritten in place went and
came. For a dynamic table as input, the refresh that changed it tells which rows went and came; where several
refreshes lie between, the two lists of rows are compared by the rows themselves.

- *Rows of one relation*: the table's query runs over the rows that came. The rows that went take the rows they
  answered with them.
- *First row of each key*: the keys of the rows that came and went are the keys touched. The table keeps, for each
  key, the identities of its input rows, so the query runs over the rows of those keys alone and answers each
  key's row anew. A key whose first row is the row it was keeps its row untouched.

The table's rows stand in the order its query answers them, which is the order of the input rows they came from;
a refresh by change puts each new row at the place of its input row. Which rows count as inserted, copied and
deleted, and which micro-partition each row lies in, are computed as the whole query's comparison computes them -
by matching rows of one content in order - for the contents the change touches alone.

Beside the query, the refresh goes one by one through the rows that came, went or were asked about. What stands
between two of them - rows, identities, the places input rows answered at - is taken over as a block of references,
and micro-partitions are kept as runs of rows; so what follows the table's size is a copy of a few numbers and
references a row, and one look at a row's kept hash. The change of a stored table is found in the chunks of 1,024 rows a write touched: an append and an
update in place leave the other chunks as they were; a delete moves the rows behind it, which are then compared.

After a refresh by the whole query the table does not know which input row answered which of its rows. The first
refresh by change after it asks once, with a query that answers only the places (the condition and the window, no
item), over the input as the earlier refresh read it.

### What is kept, per dynamic table

- the input as the last refresh read it: a table's two lists (rows and identities), which share every unchanged
  chunk with the table and keep a replaced row reachable until the next refresh; or a reference to the refresh
  read of a dynamic table;
- one number per input row (where its rows stand among the table's) and one per row of the table (a hash);
- for a keyed query, each key with the identities of its input rows.

Beside that the table holds its rows once: the rows its next refresh is compared with are the lists its last
refresh holds, row for row, and a list of their own only for a row that is compared another way than it reads (a
whole number of a small class, a decimal, a floating-point number or a timestamp with a zone among its values).
Rows that hold an equal timestamp without a zone - the moment of their batch, the moment a scan saw them - hold
one object for it between them.

## With the write-ahead log

With `durability.walEnabled=true` a refresh of the schedule, and an `ALTER DYNAMIC TABLE … REFRESH` sent as a request
of its own, are logged **as what they published**, a record for each table refreshed - not as the statement, and with
no checkpoint. A record holds the rows that came, which of the rows held before stay, each row's identity and
micro-partition where they are not what they were, the refresh's row of the history, its data timestamp, and the
names of its inputs with the place in the log at which it read them. It costs what the refresh changed: a few hundred
bytes for a refresh that found nothing new. Up to 64 KB of rows lie in the record; more lie in a file in
`wal-refreshes/` beside the log, which the record names and the next checkpoint removes. The refresh is durable once
its record is, before anything can read it.

A refresh by the change of its input computes with the engine let go on such an engine as on any other, and writes
its rows out before it takes the engine again: what is written holding the engine is the short record.
A refresh by the whole query runs its query holding the engine, as without the log; one that leaves 1,000 new rows or
more then lets the engine go once to write them out, and is published if no table it read was replaced and no other
refresh of the table was published meanwhile (rows its inputs took are the next refresh's). Otherwise it is computed
again and written out holding the engine.

**A restart** puts each refresh back at its own place among the transactions, without running the table's query and
without reading its inputs. What it brings back is what was there: the rows in their order, their identities and
micro-partitions, the refreshes kept for time travel with their times, `DYNAMIC_TABLE_REFRESH_HISTORY` (a refresh that
failed included), the changes pending in the streams on the table. The table's next refresh goes on by the change of
its input, from where the logged one looked, after one pass over the input that maps the table's rows. It reads its
whole query instead - and lists every input as changed - where the log cannot say what the refresh read:

- a checkpoint was written after the table's last refresh, or between that refresh's look and its publication: a
  snapshot keeps the table's rows and not what the next refresh follows;
- work the log did not hold yet was applied when the refresh looked or was published: a load of files, say, whose
  checkpoint waits for another session's transaction;
- the replay did not store the rows the engine first stored (it tells by the number of rows stored, each input's
  row count and a few of its rows), or could not re-apply something the log holds.

What differs after a restart: the first refresh, the one `CREATE DYNAMIC TABLE` ran, is run again by the replay of the
CREATE, as one inside a block is by the replay of the block: its times in the history are those of the statement's
start, its `QUERY_ID` is another. A refresh whose file is gone or unreadable is listed by
`DatabaseEngine.getWalReplayFailures()`; its table keeps the rows of the refresh before.

A process that ends while a refresh computes, or before its record is whole, leaves the table as the refresh before
left it; what it had written out is removed at the next start.

An engine of a version that does not know these records refuses to open the log and changes nothing
(`docs/persistence.md`, "The log's files").

The log grows by what refreshes change until a checkpoint is written: the schedule's refreshes no longer write one
each, so set `durability.checkpointInterval` on an engine that runs for long; one on a data directory
(`docs/persistence.md`) writes checkpoints by itself. A refresh counts towards the interval as a transaction does.

## A clustering key: the rows grouped for the reads on the key

`CLUSTER BY (columns)` on a dynamic table changes nothing in what a refresh computes, keeps or publishes: the
table's rows stand in the order its query answers them, a refresh by change follows that order, and a stream, a
read at a past point and the refresh history are what they are without a key. What the key adds is for the queries
that filter on it (`docs/scope.md`, "CLUSTER BY", has the rule of the skipping):

- For each chunk of 1,024 rows of a refresh the table keeps the least and the greatest value of each key column,
  drawn in one pass the first time a filter on the key reads that refresh, and a filter that opens with a
  comparison of a key column skips the chunks that cannot match.
- Rows written in turn for many key values leave every chunk holding every value, and nothing to skip. So the
  table lays the rows of its last refresh out **grouped by the first key column that is named as it is** - the
  same row lists, none copied, in a second list of references, one such list a table - and a read whose filter
  opens on that column reads that list. The rows of one value stand in it in the order the refresh left them in,
  the values in the order the rows first show them. A column that holds more than one value for every eight rows
  groups nothing, and the list is then the refresh's own.
- Such a read is handed its rows copied as it reads them: the rows of the chunks its filter skips are never
  copied. Every other read is handed a copy of every row, as before.

**When the grouped list is made.** By the first read filtered on that column after a refresh that changed the
rows (a refresh that found nothing keeps the rows and their list), in one pass over the rows. It is
told by the refresh whose rows it holds, never by a time; it is not saved (an engine that starts again lays it out
at the first such read) and goes with the table.

**No reader waits for it.** While one reader lays the rows out, every other reader of the table reads the
refresh's own list, as does a reader of an earlier refresh. A statement that holds the engine alone (a DDL
statement, or a statement that writes on an engine whose statements do not compute beside each other) lays nothing
out and leaves it to the next query. A refresh lays nothing out and reads no grouped list: a dynamic table that
reads another reads it in the order its refresh left, so what the refresh computes by the change of its input and
by its whole query are the same rows in the same order (`dynamicTables.verifyDelta` holds them against each other).

**What a query sees.** The same rows either way. A read not filtered on that column reads them in the refresh's
order; a read of one value of it answers them in the refresh's order from either list; only a read over several
of its values with no ORDER BY comes value by value from the grouped list and in the refresh's order otherwise.

## Configuration

| Property | Default | |
|---|---|---|
| `dynamicTables.deltaRefresh` | `true` | Off, every refresh that has something to read reads the whole query. |
| `dynamicTables.refreshBesideRequests` | `true` | Off, a refresh by change holds the engine alone while it computes, as every other refresh does. |
| `dynamicTables.verifyDelta` | `false` | On, every refresh by change is also computed from the whole query and compared - rows and their kinds, order, identities, statistics, micro-partitions; a difference fails the refresh and names the first one. Costs the whole query at each refresh: for a test environment. |

`storage.clustering=false` switches the chunk statistics, the skipping and the grouped list off together.

`storage.sharedCells=true` (an experiment, off by default) stores the rows a refresh adds - and the rows written
to a table - through a small table per column of the values written lately: a cell whose value equals one of them
is kept as that value's object, so a column of a few hundred distinct timestamps or short texts keeps a few
hundred objects. A row the refresh keeps from the one before it stays the object it was, and what a read answers
is the same either way.

An embedding program can ask a table which way its last refresh took: `DynamicTable.getLastRefreshPath()` answers
`DELTA`, `UNCHANGED` or `FULL: <the reason>`, and `getLastRefreshRowsRead()`, `getLastRefreshKeys()` and
`getLastRefreshRowsMapped()` what it read. The engine logs the same at DEBUG.
`getRefreshesComputedBeside()` and `getRefreshesDiscarded()` count the refreshes that computed with the engine let
go and were published, or discarded; `QueryExecutor.listenToRefreshesBeside` tells of each as it goes.
The logger `dev.frostlake.executor.RefreshAside` tells at DEBUG, for each refresh published so, how long it held
the engine to look, computed holding nothing, waited for the engine and held it to publish - or, for a refresh that
shares the engine, how long it shared the data to look, computed holding nothing, waited for the table's rows and
held them to publish.
