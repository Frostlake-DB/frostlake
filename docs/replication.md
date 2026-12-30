# Database replication between accounts

Frostlake runs Snowflake's database replication between Frostlake accounts: a database of one account is made a
**primary** and enabled for other accounts, each of those accounts creates a **secondary database** of it, and a
refresh copies the primary's state into the secondary, which is read-only in between. An account is one engine:
its identity is `organization.name`, `account.name` and `account.id` (the locator) in `frostlake.properties`.

The statements are the documented ones of *database* replication. Failover, replication and failover *groups*, the
organization's switch and the history functions are not built: see [What is not there](#what-is-not-there).

## The statements

On the account that holds the database:

```sql
ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS myorg.account2, myorg.account3 [IGNORE EDITION CHECK];
ALTER DATABASE sales DISABLE REPLICATION [TO ACCOUNTS myorg.account3];
SHOW REPLICATION DATABASES [LIKE '<pattern>'] [WITH PRIMARY myorg.account1.sales];
```

On an account the database is enabled for:

```sql
CREATE DATABASE sales AS REPLICA OF myorg.account1.sales [DATA_RETENTION_TIME_IN_DAYS = 3] [COMMENT = '…'];
ALTER DATABASE sales REFRESH;
```

- `ENABLE REPLICATION TO ACCOUNTS` makes the database a primary and adds the accounts to those a replica may be
  created and refreshed in; an account named again is kept once. `DISABLE REPLICATION` takes the named accounts
  away, or all of them, and the database stays a primary: it is still listed. `IGNORE EDITION CHECK` is read and
  changes nothing, as no engine has an edition.
- An account is `organization.account`, or an account's locator alone; names compare without regard to case. An
  identifier of more parts is refused: `account identifier 'A.B.C' has too many qualifiers`.
- A primary may be replicated within its own account, which needs no enabling of its own while replication is
  enabled for any account.
- Only an administrator of the account (ACCOUNTADMIN) enables and disables replication and creates a secondary
  database; a refresh asks for OWNERSHIP of the secondary database.
- The SNOWFLAKE database is no primary, and a secondary database is none either: `Database 'SALES' is a secondary
  database.`
- `CREATE DATABASE … AS REPLICA OF` takes no `WITH TAG`.

- A primary is not dropped, nor replaced by `CREATE OR REPLACE DATABASE`, while a secondary database of it is there, in
  its account or in another one of the process: `Database 'SALES' cannot be dropped: it is the primary of the secondary
  database 'MYORG.ACCOUNT2.SALES'.` The secondary databases are dropped first; disabling replication drops none. One in
  an account of another process is not known here and holds nothing back.
- `SHOW REPLICATION DATABASES` lists a database to a role that holds a privilege on it, or MANAGE GRANTS, and with it
  the databases of the other accounts it is linked with.
- A database made from a share (`CREATE DATABASE … FROM SHARE`) is read-only and holds nothing here.

`ENABLE FAILOVER TO ACCOUNTS` and `DISABLE FAILOVER [TO ACCOUNTS …]` are read too, and the accounts kept and listed
in `failover_allowed_to_accounts`; nothing is ever failed over, and `ALTER DATABASE … PRIMARY` is refused as an
unsupported feature.

## How one account finds another

A statement that names another account looks for it in this order:

1. **the engine itself**, when the name is its own;
2. **an engine of the same process**: every engine registers itself under `ORGANIZATION.ACCOUNT` as it is made and
   leaves as it shuts down (`replication.register=false` keeps one out; a clone made by `cloneInstance()` never
   registers). Where several engines carry one identity, the one made last answers;
3. **a server at a URL**, configured on the engine that asks:

   ```properties
   replication.peer.MYORG.ACCOUNT1=http://account1.internal:18082
   replication.peer.MYORG.ACCOUNT1.user=REPLICATOR
   replication.peer.MYORG.ACCOUNT1.password=…
   ```

   `CREATE DATABASE … AS REPLICA OF` and every refresh ask that server: see
   [Two accounts on two servers](#two-accounts-on-two-servers).

**An account no peer is known for** is taken at its word by default: `ENABLE REPLICATION TO ACCOUNTS` keeps the
account, `CREATE DATABASE … AS REPLICA OF` declares the secondary database with its primary, and only a refresh is
refused (`Secondary database 'X' cannot be refreshed: the account of its primary '…' is not known to this
account.`). That is what infrastructure tooling run against one engine relies on. With
`replication.unknownAccounts=refuse` both statements answer `Account 'ORG.ACCOUNT' does not exist or not
authorized.` instead.

Where the account is known, the primary is asked. `CREATE DATABASE … AS REPLICA OF` and every refresh are refused
unless the database is there (`Primary database 'ORG.ACCOUNT.DB' does not exist or not authorized.`), is a primary
and is enabled for the account that asks (`Replication of database 'ORG.ACCOUNT.DB' is not enabled to account
'ORG.ACCOUNT2'.`).

### Two accounts in one process

```java
EngineConfig one = new EngineConfig();
one.setProperty("organization.name", "MYORG");
one.setProperty("account.name", "ACCOUNT1");
one.setProperty("account.id", "LOC1");
DatabaseEngine primary = new DatabaseEngine(one);

EngineConfig two = new EngineConfig();
two.setProperty("organization.name", "MYORG");
two.setProperty("account.name", "ACCOUNT2");
two.setProperty("account.id", "LOC2");
DatabaseEngine secondary = new DatabaseEngine(two);

primary.execute("ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS myorg.account2");
secondary.execute("CREATE DATABASE sales AS REPLICA OF myorg.account1.sales");
secondary.execute("ALTER DATABASE sales REFRESH");
```

Neither a network nor a login stands between the two. The same holds for the engines one JDBC driver shares by
name (`jdbc:frostlake:direct:<name>`) and for any host that serves several engines, as long as each engine's
configuration carries an identity of its own: engines left at the default identity are all `ABCORG.ABC12345`.

### Two accounts on two servers

Each account is a server in a process of its own, on one machine or on two. The one that holds the primary needs its
identity:

```properties
organization.name=MYORG
account.name=ACCOUNT1
account.id=LOC1
```

The one that holds the secondary needs its own, and where the other one is:

```properties
organization.name=MYORG
account.name=ACCOUNT2
account.id=LOC2
replication.peer.MYORG.ACCOUNT1=http://account1.internal:18082
```

The statements are those of [above](#the-statements): `ENABLE REPLICATION TO ACCOUNTS myorg.account2` on the first,
`CREATE DATABASE … AS REPLICA OF myorg.account1.sales` and `ALTER DATABASE … REFRESH` on the second. Only the
secondary's account calls the other one, so only the primary's has to be reachable. A task refreshes on a schedule; it
stands in another database than the secondary, which is read-only:

```sql
CREATE TASK ops.public.refresh_sales SCHEDULE = '10 MINUTE' AS ALTER DATABASE sales REFRESH;
ALTER TASK ops.public.refresh_sales RESUME;
```

- **The protocol is Frostlake's own**, not Snowflake's, which is not published: a Frostlake server does not replicate
  with a Snowflake account. Run the same version on both sides: a copy holds the engine's own saved objects, and one
  that this version cannot read is refused.
- **A refresh is sent the tables that changed**, each whole and packed on its way: 1.5 million rows of four columns
  took about 2.5 seconds between two servers of one machine, and 24 MB. A table no statement wrote since the last
  refresh is not sent again, whatever its name is by now; the database's objects always are, and with them the rows of
  its dynamic tables. Where nothing at all changed the primary says so, and the secondary stays as it is: nothing is
  built and nothing is written to its log. What a secondary holds is known as long as both servers run: the first
  refresh after the primary was started again brings every table, and so does the first after the secondary was,
  unless its write-ahead log applied a refresh again as it started. The log is written the changed tables too
  (see [Restarts](#restarts)).
- **What goes wrong changes nothing.** An account that cannot be reached, a server that is another account than the
  one named, an answer that breaks off: the refresh is refused (`Account 'MYORG.ACCOUNT1' could not be asked at
  http://account1.internal:18082: Connection refused`) and the secondary stays as it was and readable. A server that
  stays silent for `replication.copyWaitMillis` is given up, and a cancel or the statement's timeout ends a refresh on
  its way. The other sessions of the secondary's account run on while a copy is waited for and read.
- **Who may ask.** A server that asks for no sign-in (`http.authentication=none`, the default) hands an enabled
  database to whoever names an account it is enabled for, as it answers every client's statements. With
  `http.authentication=password` the user configured for the peer has to be one the role ACCOUNTADMIN is granted to: a
  copy holds the rows as they are stored, whatever masking and row access policies are set on them. The policies
  travel with the copy and hold on the secondary.
- **Between machines use `https://`** (`http.tls.port` on the primary's server): over `http://` the password and the
  rows are readable on the way. The certificate has to be one the secondary's Java trusts; for one of your own name a
  trust store with `-Djavax.net.ssl.trustStore=…`.
- The secondary's server takes objects of the engine's own classes and plain Java values from an answer, and refuses
  any other class. Configure only servers you trust all the same: their functions and procedures run in the secondary.

## A secondary database is read-only

Whatever would change a secondary database or an object in it is refused before it runs:

```
Database 'SALES' is read-only
```

- a CREATE, ALTER, DROP, UNDROP, COMMENT or TRUNCATE of a schema or of any object in it, however it is named - in
  full, or by a session that stands in the database; an ALTER that renames an object into it or swaps one with an
  object of it;
- INSERT, UPDATE, DELETE, MERGE and COPY INTO one of its tables, a multi-table INSERT that names one;
- `seq.NEXTVAL` and `TABLE(GETNEXTVAL(seq))` on one of its sequences;
- `EXECUTE TASK`, `ALTER TASK … RESUME`, `ALTER ALERT … RESUME` and `ALTER DYNAMIC TABLE … REFRESH`: nothing is
  scheduled or refreshed in a secondary database;
- a stream created, in any database, on one of its tables or views, and a write that consumes one of its streams;
- the database's own tags, and `SWAP WITH`.

A procedure or a block is refused at the statement of it that writes.

What goes on:

- every read - queries, SHOW, DESCRIBE, GET_DDL, USE, a SELECT from one of its streams - and clones and copies made
  of it elsewhere (`CREATE DATABASE c CLONE sales` is an ordinary database);
- `GRANT` and `REVOKE` on the database and its objects: a primary's grants are not replicated, so the secondary
  account grants its own;
- the secondary database's own statements: `ALTER DATABASE … REFRESH`, `RENAME TO`, `SET` and `UNSET` of its
  comment and parameters (which are its own, not its primary's), `COMMENT ON DATABASE`, `DROP DATABASE` and `CREATE
  OR REPLACE DATABASE`;
- everything that is the account's: warehouses, roles, users, integrations, other databases.

## What a refresh brings

`ALTER DATABASE <secondary> REFRESH` asks the primary's account for a copy of the primary as it stands at one
moment and puts it in the secondary's place in one step. The copy holds what the primary's transactions had
committed at that moment: a transaction that had not committed is not in it, and one that had is in it whole. A
statement of the secondary's account reads what the database held before the refresh or what it holds after, never
a part of each; a statement that runs while a refresh arrives finishes on the content it started with. A refresh
that fails leaves the secondary as it was, and what was dropped on the primary since the last refresh is gone from
the secondary after the next.

| Arrives | Arrives changed | Stays behind |
|---|---|---|
| schemas, with their comment and the parameters set on them | tasks: suspended, without their run history | temporary tables and other temporary objects |
| permanent, transient and interactive tables with their rows, constraints, comments, clustering, tags and policies | alerts: suspended | hybrid, event, external and Iceberg tables |
| views, secure views, semantic views; materialized views (the definition) | dynamic tables: the rows of the last refresh; never refreshed on the secondary | stages and their files, pipes |
| sequences, at the primary's position | | secrets, Cortex search services, Streamlit apps, services, image and artifact repositories |
| file formats, functions, procedures | | a task that was never resumed or run |
| streams, with the changes they had not consumed | | the tables' load history and time-travel history |
| masking, row access, projection, aggregation, join, privacy, storage lifecycle, password, session, authentication and packages policies; network rules; tags | | every privilege and every owner |
| notebooks, contacts | | the primary database's own comment, parameters, tags and roles |

- Everything brought is owned by the role that owns the secondary database; no grant comes with it. Privileges are
  granted in the secondary's account: a grant on the secondary database or on an object in it stays over the
  refreshes for as long as the object does, and goes with an object the primary dropped.
- The secondary database's own comment, parameters, tags and database roles stay as its account set them.
- A table of the secondary is a table of its own account - its identity there is not the primary's, and stays the
  same from refresh to refresh and over a restart while the primary's table is the same table.
- Time travel on a secondary table reaches back to its last refresh: the primary's history does not arrive, and a
  refresh gives the table one version. A table whose changes are tracked - on the primary, or because a stream of the
  secondary's account reads it over a view - keeps the versions of the refreshes before it as well.
- A stream of another database of the secondary's account, on a view over a secondary table, reads on over a refresh:
  the rows the refresh changed are its changes, an updated row an update.
- A view or a routine may name another database: it arrives, and fails on the secondary until that database is
  there too. Any other reference that leaves the database refuses the refresh - `Dangling references in the
  snapshot. Correct the errors before refreshing again. The following references are missing (referred entity <-
  [referring entities]): TABLE OTHER.PUBLIC.FAR <- [TABLE SALES.PUBLIC.CHILD]` -: a foreign key to or from a table
  of another database, a column default that draws from another database's sequence, a policy or a tag of another
  database, a materialized view over another database's table or one that is invalid, a stream whose table is in
  another database, was dropped, or is of a kind that stays behind (a stream on a stage too), and a password,
  session or authentication policy of the database that is set on the account or on a user.
- The copy is taken while the primary's queries run; statements of the primary that write wait for it, for a time
  that grows with the number of the database's objects and not with its rows. Between two engines of one process the
  secondary's tables hold the primary's own rows, not copies of them.
- A refresh sent on its own lets its engine go while it waits for the primary and builds the new content. One sent
  inside a block or a procedure keeps its engine, and waits for the primary's account at most
  `replication.copyWaitMillis` milliseconds (60000 by default) before it is refused with `Database '<name>' could
  not be read for a refresh: its account was not free within <n> milliseconds.`
- What a refresh carries follows the documentation of database replication and was not measured against an
  account.

An embedding program has the two halves: `DatabaseEngine.copyOfDatabase(name)` answers a `DatabaseCopy`,
`DatabaseCopy.writeTo(OutputStream)` and `DatabaseCopy.readFrom(InputStream)` carry one between processes, and
`DatabaseEngine.applyReplica(name, copy)` puts one in a secondary database's place.

`GET_DDL('DATABASE', …)` and `INFORMATION_SCHEMA.DATABASES` answer a secondary database as any other.

## Restarts

A snapshot keeps a primary's accounts, for replication and for failover, and a secondary database with its primary
and its content, saved as an ordinary database's content is. On an engine that keeps a write-ahead log the
statements above are logged and read again at the next start **without asking any other account**: a replayed
`CREATE DATABASE … AS REPLICA OF` declares the secondary as the log has it, whether or not its primary's account is
there. `ALTER DATABASE … REFRESH` is never written to the log as a statement: each refresh writes the copy it
applied to a file in `wal-replicas/` beside the log and logs a record that names the file, so a restart applies the
refresh again from its own disk, at its place among the statements logged around it, and a checkpoint removes the
files. The file holds the database's objects and the rows of the tables that changed; for any other table it names
the one that held the rows before the refresh, which the restart finds as the refreshes before it, or the checkpoint,
left it. Where one of those files is lost or cannot be read, the refreshes that lean on it are not applied either: the
replay lists them among its failures, the secondary stays at the last refresh that could be applied, and the next
refresh writes every row again. An engine of a version before this record stops its replay at the first one it meets
and lists what it left out among its replay failures.

## Properties

| Property | Default | Meaning |
|---|---|---|
| `organization.name`, `account.name`, `account.id` | `ABCORG`, the locator, `ABC12345` | the account's identity |
| `replication.register` | `true` | whether the engine is findable by the other engines of its process |
| `replication.peer.<ORG>.<ACCOUNT>` (`.user`, `.password`) | none | another account's server, names in upper case, with who to sign in as where it asks |
| `replication.unknownAccounts` | `accept` | `refuse` answers a statement that names an account no peer is known for as a missing account |
| `replication.copyWaitMillis` | `60000` | how long a refresh that cannot let its own engine go - one inside a block or a procedure - waits for the primary's account to be free, and the longest another account's server may stay silent |

## What is not there

- **Replication with a Snowflake account**: the protocol between servers is Frostlake's own.
- **The other side's rows in `SHOW REPLICATION DATABASES`** where it is another process: the statement asks no server,
  so a secondary is listed without its primary's row, and a primary without its secondaries'.
- **Failover**: `ENABLE | DISABLE FAILOVER` keep their accounts for the listing, `ALTER DATABASE … PRIMARY` is
  refused, and no secondary is ever promoted.
- **Replication and failover groups**: `CREATE | ALTER | DROP REPLICATION GROUP | FAILOVER GROUP` are kept as
  declared and replicate nothing ([scope.md](scope.md)).
- **The organization's switch**: `SYSTEM$GLOBAL_ACCOUNT_SET_PARAMETER(…, 'ENABLE_ACCOUNT_DATABASE_REPLICATION',
  …)` is no function here; every engine replicates.
- **The history functions**: `DATABASE_REFRESH_PROGRESS`, `DATABASE_REFRESH_HISTORY`, `REPLICATION_USAGE_HISTORY`,
  `SYSTEM$DATABASE_REFRESH_PROGRESS`.
- **`SHOW REPLICATION ACCOUNTS`** answers its columns and no rows.
- The sentences of the refusals, and what `SHOW DATABASES` reports for a secondary, were not measured against an
  account: they follow the documentation where it speaks and are the engine's own elsewhere.
