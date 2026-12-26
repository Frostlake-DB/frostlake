# Keeping data across restarts

Frostlake keeps everything in memory, and by default the data ends with the process. One setting keeps it: a **data
directory**.

```sh
data/start-http-server.sh --data ./mydir                                    # the launch script
java -cp … dev.frostlake.http.DatabaseHttpServer 18082 --data ./mydir        # the server itself
java -Ddata.directory=./mydir -cp … dev.frostlake.http.DatabaseHttpServer    # a system property, or the line
data.directory=./mydir                                                      # in frostlake.properties
jdbc:frostlake:file:./mydir                                                 # an engine inside an application
```

All of them mean the same directory, laid out the same way, and each opens what another wrote - one at a time. A
directory that is missing is made. As it starts the server prints one line:

```
Data directory /srv/mydir: restored 12 tables with 1,500,000 rows in 4.6 s, from checkpoint cp-7 and 312 log records
```

An application that builds its own engine sets `data.directory` in the `EngineConfig` it gives `new DatabaseEngine(…)`
or `new DatabaseHttpServer(…)`, and finds the same facts in `DatabaseEngine.getRestoredData()`.

## What is kept

A committed statement is on the disk before its client is answered: it is appended to a write-ahead log and forced
out. Kept are databases, schemas, tables and their rows, views, sequences, functions, procedures, streams with what they
have not handed out yet, tasks and alerts with their state and history, dynamic and interactive tables, roles, users,
grants and policies, secondary databases, the points time travel reads, and the files of internal stages (in `stages`
inside the directory, unless `stage.internal.localRoot` puts them elsewhere).

Not kept:

- **sessions**: their variables, parameters and current database, and the results `RESULT_SCAN` reads. A client opens a
  new session;
- **temporary tables, stages and other temporary objects**, which end with their session;
- **a transaction that was open**: only a `COMMIT` is kept;
- **`QUERY_HISTORY`**, which starts empty;
- the files of external stages, which are wherever the stage says.

After a restart:

- **the scheduler** of a server started as its own process starts with it, so started tasks and alerts run again and
  dynamic tables refresh on their lag. An engine inside an application - `jdbc:frostlake:file:` too - starts none by
  itself, on the same directory either (`docs/http-api.md`, "Scheduled work");
- **a dynamic table's** first refresh after a checkpoint reads its whole query; one the log still holds is followed by
  the change of its input (`docs/dynamic-tables.md`, "With the write-ahead log");
- **Snowpipe Streaming channels** go on at their committed offset token (`docs/snowpipe-streaming.md`, "Channels across
  a restart");
- **a secondary database** has the content of its last refresh, without asking its primary (`docs/replication.md`,
  "Restarts");
- **a file given with `-f`** runs at every start. Write it so that it can: `CREATE … IF NOT EXISTS`, not `CREATE OR
  REPLACE`, which would replace the tables just restored.

With `concurrency.parallelWrites=true` a data directory works as without it, and less runs side by side than in memory:
the shorter holds that switch gives an engine without a log - two statements into different tables applying at once,
refreshes of dynamic tables sharing the engine, DDL in different databases side by side - are not taken on an engine that
keeps one. Statements still compute beside each other, and hold all of the data to apply what they computed.

## Checkpoints

The log holds statements, and a start runs again those it holds. So that it does not grow for ever the engine writes a
**checkpoint** now and then, after which the log begins again. While a checkpoint is written every statement waits.

A checkpoint has two parts, both in `wal-checkpoints`:

- `rows/r-<n>.dat` hold rows. A checkpoint writes the rows no checkpoint before it wrote, and later ones name them where
  they lie, so a row is written once however often its table changes. A clone's rows, and those a table held at a past
  point, are the same rows and are written once with them;
- `cp-<n>/state` holds everything else - every object, the history, and for each table which rows it has and where they
  lie - and is written whole each time.

On one machine, with rows of about 1 KB:

| | 200,000 rows | 1,500,000 rows |
|---|---|---|
| the first checkpoint: its time, which is how long statements wait | 0.4 to 0.6 s | 2.3 s |
| its size on the disk | 194 MB | 1.45 GB |
| one after a few rows changed, or none | 0.1 s | 0.1 s |
| one after every 100th row changed | 0.1 s, 2 MB | 0.15 s, 15 MB |
| a start from the checkpoint alone | | 3.2 s |
| what 90 MB of logged `INSERT` statements add to a start | 8 s | 8 s |

A checkpoint costs what changed since the last one, and the size of the state beside the rows; the log costs what was
done since. So by default (`auto`) a checkpoint is written when the log has outgrown the last one:

- the log holds 64 MB and half the size of the last checkpoint's state; or
- the logged statements took 10 seconds of processor time and five times what writing the last checkpoint takes, at
  100 MB a second. Short statements that work long, an `UPDATE` of a large table say, are few bytes in the log and are run
  again by a start all the same.

So a database is checkpointed every 64 MB of steady loading, a large one as a small one, each time for about as long as
the rows since the last one take to write. The first checkpoint writes every row there is, and so does the first after a
column was added to a table or dropped from it, for that table. So does one now and then for a table whose rows many
scattered updates have left in too many places. A start after a crash replays what was logged since: with a log near its
limit that can be several times what the last checkpoint took to write.

**The disk it takes.** A row that was deleted or replaced stays in its file until enough of the file is such rows; then
a checkpoint writes the file's remaining rows again and deletes it. Reckon with twice the size of the rows the
database holds, those kept for Time Travel and `UNDROP` included, and somewhat more for a moment. A clone counts for
nothing until its rows or its source's are written again, and as a table of its own from then on.

`durability.checkpointInterval=<n>` writes one after every n transactions instead, and `0` none while the engine runs.

A task's run and an alert's evaluation cost what they changed: each statement they ran is logged as it commits, and
one short record holds the row of the history and the state the task or the alert is left in. A restart runs those
statements again, in their places among the sessions', and no task: a run a crash cut short keeps the statements it
had committed, has no row in the history, and is not gone on with - the task runs again when it is next due.

Some work still writes a checkpoint of its own whatever the size, because the log cannot hold it. In a session's
statement or a task's run alike:

- a write that calls a Java, JavaScript, Python or Scala function not declared `IMMUTABLE`, or a table function in one
  of them: called again it may answer otherwise;
- a `CALL` of a Java, Python or Scala procedure;
- a `COPY` that fails inside a block or a procedure that goes on after it;
- a scan of staged files that meets a value it cannot read;
- a query that acts on the server: `SYSTEM$TASK_DEPENDENTS_ENABLE`, `SYSTEM$CANCEL_QUERY`, a `TO_QUERY`.

Without `concurrency.parallelWrites=true` so does a `CALL` or a block a session sends that fails after some of its
statements committed, or that runs `EXECUTE TASK` or `EXECUTE ALERT` inside.

**What a statement reads of files** goes to the log with it: the rows a `COPY` or a pipe loads with their load history,
the staged files a write scans (`INSERT … SELECT FROM @stage`, `CREATE TABLE … AS`, `MERGE`), the script
`EXECUTE IMMEDIATE FROM` runs. A restart reads none of those files again, so it does not matter what became of them, and
`PURGE = TRUE` deletes its files at once. Up to 64 KB lie in the log's record; more lies in a file of its own in
`wal-refreshes`, written once while the statement runs and let go by the next checkpoint. It counts as log: a load of 1 GB
makes a checkpoint due. A `COPY` writes the rows it stores; a scan writes
every column of the files it reads, whatever the query keeps of them.

**A stop** - Ctrl+C, `SIGTERM`, `docker stop` - lets running statements end and writes a checkpoint where that takes less
time than replaying the log would, so the next start is quick. Nothing depends on it: a stop that is cut short, by the
10 seconds `docker stop` allows say, leaves the checkpoint before it and the whole log, and the half-written checkpoint
is removed at the next start. Give a large database longer (`docker stop -t 60`).

## A crash

After `kill -9`, an exhausted heap or a power cut the next start restores the last checkpoint and replays the log: every
committed statement is there. A record the crash cut in the middle was never answered to its client; it is dropped.

**A `COMMIT` that fails is not there after a restart.** Its record is written before its changes are put in place, so a
commit the disk refuses changes nothing. Where putting them in place fails after that, the changes are undone and the
record is marked as taken back, on the disk, before the client is told `Failed to commit transaction`. If the disk
refuses the mark too, the message ends `… the write-ahead log could not be corrected either, so whether the work is there
after a restart is not certain, and nothing more is logged until it can be corrected`: every later commit tries the
correction first, and is refused while it fails. A checkpoint that can be written settles it as well.

**DDL is applied before it is logged.** Where the disk then refuses its record the engine writes a checkpoint instead. If
that fails too the statement fails with `… its work is applied and not on the disk: a restart loses it unless a checkpoint
is written before`, and until a checkpoint succeeds nothing is answered that could rest on that work: every statement,
reads too, is refused, and a `COMMIT` of a transaction that wrote rolls it back and says so. Statements that write try
the checkpoint again each time, reads now and then.

Where something cannot be restored the server says so as it starts:

- **a logged transaction that cannot be run again** (its handler's language module is missing from the classpath, say)
  is rolled back, the rest is restored, and a `Warning:` names the first one. The log keeps it: a later start tries
  again, and before a checkpoint cuts the log it is copied to `wal.log.damaged` in the directory.
  `durability.walReplayStrict=true` refuses to start instead;
- **a damaged record** ends the replay there; the log is kept as it was in `wal.log.damaged`, and a `Warning:` says so;
- **a checkpoint that cannot be read**, its state or a file of rows it names, stops the start and changes nothing, since
  all but the log's statements would be missing.
  `durability.walReplayStrict=false` starts without it.

## What a start refuses

Each with one line that names the directory, exit status 1, and nothing written:

- a directory another process has open (a lock on `frostlake.lock`, which the system lets go however that process
  ends; the file itself stays and is harmless);
- a directory that holds files and no Frostlake data - a server only; `jdbc:frostlake:file:` takes it;
- a directory that cannot be made, read or written;
- a directory or a log a later version wrote, by the number of its format, or because the log holds a whole record of a
  kind this version does not know. The line names the version that wrote it; every byte stays as it was. A torn record
  at the log's end, or damage, is told from that by the record's checksum. A directory of an earlier version is taken
  over as it starts; going back to that version afterwards is not supported ("The log's files");
- a directory kept by snapshots (`persistence.enabled=true`, `jdbc:frostlake:file:…?wal=false`), which has no log;
- checkpoints without their `wal.log`;
- a second setting that contradicts the first: `persistence.enabled=true`, `durability.walEnabled=false`, or another
  directory in `data.directory`, `persistence.directory`, `durability.walFile` or the environment variable
  `SQL_ENGINE_DATA_DIR`. `durability.walEnabled=true` and the same directory again are no contradiction.

## The log's files

`wal.log` is a directory, and the log is the file `log` in it. Versions up to 0.7 kept the log in a file `wal.log`, and
opened a log of a later format by cutting off what they could not read. None of them opens a directory of that name:
they refuse to start and change nothing. The first start of this version on such a directory replays the old file and
then moves the log; until the start has succeeded the old file is left as it was, for the version that wrote it.

The log begins with the number of its format and the version that began it, and every record has a length and a checksum.
A version that changes what a directory holds in a way an earlier one would misread raises the number, which the earlier
one refuses.

This version opens what 0.5.0, 0.6.0, 0.7.0 and 0.8.0 wrote, a directory with a log or one kept by snapshots
(`persistence.enabled`). 0.6.0 and 0.7.0 do not read a snapshot or a checkpoint of 0.5.0: 0.5.0's directory goes to this
version as 0.5.0 left it.

**The first checkpoint of 0.8.0 or later is the point of no return.** Versions up to 0.7 wrote every row again in every
checkpoint, in one file for each table. This version opens such a directory and leaves its checkpoint as it was; the
first checkpoint it writes, while it runs or as it stops, is in the form described above, raises the log's format and
deletes the former one. No version before 0.8.0 opens the directory from then on, and nothing turns it back: copy the folder,
with the server stopped, before the first start.

## Moving, copying, starting over

Stop the server first; then the directory is an ordinary one: move it, copy it, archive it, open it on another machine
with the same or a later version. Take the whole directory, and nothing else is needed: the log, the
checkpoints, the rows they share and the stages belong together. A copy taken while a server runs is not a backup, and
nor is one `cp-<n>` alone, whose rows lie beside it. To start over, name another directory or move this one away.

A server that was set up with `durability.walEnabled=true` and `persistence.directory` (or `SQL_ENGINE_DATA_DIR`)
already has such a directory: name it with `--data`.

## Without a data directory

The settings `data.directory` stands for can still be set one by one (`frostlake.properties.example`): the log
(`durability.walEnabled`, without automatic checkpoints unless `durability.checkpointInterval` asks for them), or
periodic snapshots (`persistence.enabled`), which lose what was committed since the last one in a crash. The log's
directory is locked against a second process as a data directory is; the snapshots' is not.
