# Snowpipe Streaming

`DatabaseHttpServer` answers the REST API of Snowpipe Streaming's high-performance architecture, so a streaming
client writes rows into a Frostlake table: Snowflake's `com.snowflake:snowpipe-streaming` SDK unchanged, or any HTTP
client that follows Snowflake's REST reference. The classic architecture (`net.snowflake:snowflake-ingest-sdk`,
which writes encrypted column files to an internal stage) is not served.

The endpoints are on both listeners (`http.port` and `http.tls.port`). An error is answered as
`{"code": "...", "message": "..."}` with its HTTP status.

## Pipes

Rows are written through a pipe, named in the request's address:

- **A table's default pipe** is `<TABLE>-STREAMING`. No pipe object stands for it and none is created. It loads each
  key of a row into the column of the same name: the column spelled the same first, else the first column of that
  name in another case. A key no column answers to is left out, as a load matched by column name leaves it out. A
  column no key names is NULL, or takes the table's own value where it has a DEFAULT, an AUTOINCREMENT or an
  IDENTITY. A JSON `null` is NULL (the JSON null itself in a VARIANT column).
- **A pipe created over a streaming source** — `CREATE PIPE p AS COPY INTO t [(c, …)] FROM (SELECT … FROM
  TABLE(DATA_SOURCE(TYPE => 'STREAMING')))` — applies its SELECT to each row, the row being `$1`. Names in it resolve
  in the pipe's schema. The pipe is looked up for each batch, so replacing it changes how the next batch loads. A
  pipe over a stage takes no rows (`400 ERR_PIPE_NOT_STREAMING`).

A name in an address is read as SQL reads an identifier: `my_table-streaming` is the pipe `MY_TABLE-STREAMING`, and a
name in double quotes is exact. The default pipe of a table spelled in quotes is written `"myTable"-STREAMING` (as
the SDK writes it) or `"myTable-STREAMING"`.

### How a value is converted

A default pipe converts each value to its column's type by the engine's rules for a VARIANT:

| Column | Takes |
| --- | --- |
| VARCHAR, CHAR | a string; a number or a boolean as its text; an object or an array as its JSON text |
| NUMBER, FLOAT | a number; a string that reads as one |
| BOOLEAN | `true` / `false`; a string TO_BOOLEAN reads (`"true"`, `"yes"`, `"on"`, …); a number, false where it is zero |
| DATE, TIME, TIMESTAMP_NTZ / _LTZ / _TZ | ISO text: `2013-04-28`, `2013-04-28T20:57:01.123456789+07:00`, `20:57:01`, `20:57`, … |
| VARIANT | any JSON value as it is; a string stays a string |
| OBJECT | a JSON object; a string that holds one |
| ARRAY | a JSON array; any other value becomes an array of that one value |
| BINARY | BASE64 text |

A pipe of its own converts as its SELECT says.

### Rows that cannot be loaded

The service loads with `ON_ERROR = CONTINUE`: a row that cannot be loaded — a line that is no JSON object, a value
its column does not take, a NULL in a NOT NULL column, a text too long — is counted on the channel
(`rows_error_count`, `last_error_message`, `last_error_timestamp`, `last_error_offset_upper_bound`) and left out;
the other rows of the batch are loaded and the request is answered `200`. The batch's offset token is committed
whether or not every row was. There is no error table.

## How a batch is written

A batch is an `INSERT … SELECT … FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING'))`, run through the engine's ordinary
request path in a session opened for the request and ended with it: it takes the table's locks like any INSERT, is
checked against the role's privileges like one, and is what a stream or a dynamic table over the table sees. The
source is the one a pipe's own COPY names. While the endpoint loads a batch it stands for the batch's rows, one
VARIANT a row - the JSON object as `PARSE_JSON` reads it - which the engine is handed as values: no row is part of
the statement's text, and every batch of a pipe is loaded by the same short statement (a default pipe has one for
each set of defaulted columns its rows name). To a statement a client sends, `DATA_SOURCE` is as before a table
function that is not there outside a pipe's definition.

A batch is one INSERT, however many rows it holds, committed as it ends. When the INSERT fails on a value, the batch
is loaded again in one transaction without the rows at fault, which the failed INSERT has found by judging each row
alone, and the last of these is sent alone for the sentence the channel tells. Where the rows cannot be judged alone -
a key two of them hold - the batch is loaded by statements of up to 1,000 rows and about a megabyte, and each that fails
by halves. Either way the rows at fault are left out and the others commit together. Rows of a default pipe that
name different ones of the table's defaulted columns are loaded by a statement each, in one transaction too. A
failure that is no row's fault — the table gone, a privilege missing — fails the request and loads nothing.

### What a batch waits for

A batch waits for the engine once: for its INSERT. Everything else the request does is done before that, holding
nothing, or under what the INSERT holds:

- The body is decoded and its rows are read into values before the request asks for the engine, for the pipe as
  the request before found it (the endpoint keeps the pipes its requests found, by name).
- As the INSERT takes the engine, and before it runs, the request is let in - the user signed in where the server
  asks for it, the token's role taken -, the pipe is looked up again as that role sees it (`SHOW PIPES LIKE … IN
  SCHEMA`, and `DESCRIBE TABLE` for a default pipe), and for a pipe of its own the session is placed in the pipe's
  schema. A pipe that is the one the rows were read for is loaded through; where it is another - the pipe replaced,
  a column added, renamed or retyped, a default dropped, another role seeing it otherwise - nothing has run, and the
  request reads its rows again for the pipe found and asks again. A pipe or a table that is not there for the role is
  refused as before, and the channel told. So a change made between two batches is met by the second exactly as if
  the pipe were read anew for each batch, which it is: only under the load's hold, not in statements of their own.
- The request's session ends without the engine: nothing that ran in it could create an object, so it holds
  nothing to drop, and whether a transaction is left open under it is read without holding the engine.

Which hold the INSERT asks for is the engine's rule for any `INSERT … SELECT`: the engine alone by default, and with
`concurrency.parallelWrites=true` the engine shared while its rows are converted, and only to apply them the rows
of the table and of the streams that record it, alone (all of the data on an engine that keeps a write-ahead log
or a snapshot directory), so queries run beside the conversion, and two batches into different tables apply at
once.

A batch with a row at fault, and a default pipe's batch of rows of several shapes, wait once for each statement of
their transaction (`BEGIN`, the INSERTs, `COMMIT`). The first open of a pipe waits twice - to find the pipe, then to
run its load for no row -, an open of a pipe found before once, `:pipe-info` once; a status and a drop read nothing
of the engine unless the server asks for a sign-in, which is judged under one wait.

Where the write-ahead log is on, it keeps each load as its statement with the batch's rows beside it, the way it
keeps the result a statement read by `RESULT_SCAN`, and a restart replays the statement over those rows.

Unlike the service, which acknowledges a batch once it is buffered, the request is answered when the rows are
committed: `last_committed_offset_token` has advanced by the time the append returns.

### What the query history shows

An account does not list what Snowpipe Streaming ingests among its queries: the documentation names the channel
status, `SNOWPIPE_STREAMING_CHANNEL_HISTORY` and the event table for following a channel, and no statement. Here
each load is a statement of the engine and is listed as one, under the user and role of its request: `QUERY_TEXT` is
the short INSERT above, `QUERY_TYPE` `INSERT`, `ROWS_INSERTED` the rows of the batch the statement loaded. So are
the `BEGIN` and `COMMIT` of a batch loaded in a transaction. They are kept because the engine reads its own
bookkeeping from those rows - a time-travel point by statement, and the place a restart gives it, are found through
the logged statements of the history - and they count towards `query.history.size` like any statement. What a
request does to be let in, to find its pipe and to place its session (`USE ROLE …`, `SHOW PIPES LIKE …`, `DESCRIBE
TABLE …`, `USE SCHEMA …`) is no statement of the history and none the write-ahead log keeps: it changes nothing but
the request's own session, and the load's record carries the role it ran as and the schema it read its names in.
Nothing else an INSERT feeds is left out either: the table's `LAST_ALTERED`, its change tracking and time travel,
and its row count.

## Endpoints

### `GET /v2/streaming/hostname`

Answers, as plain text, the host name the client reached the server at, without the port. The SDK adds the port of
the account URL it was given; a REST client adds it itself.

### `POST /oauth/token`

Exchanges the request's credentials for a scoped token. Form body: `grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer`
and `scope=<host>` (optionally followed by a blank and `session:role:<role>`). The answer is the token itself as
plain text — what Snowflake's REST tutorial reads, and what the SDK reads; the REST reference's `{"token": …}` is
not what either takes. The token has a JWT's three parts with an `exp` claim an hour ahead, which the SDK reads to
renew it.

### `PUT /v2/streaming/databases/{db}/schemas/{schema}/pipes/{pipe}/channels/{channel}`

Opens a channel, or opens it again. Optional JSON body: `offset_token` (sets the channel's offset token) and
`fail_on_uncommitted_rows` (read and never refused: a batch is committed before its request is answered, so a
channel has no uncommitted rows).

```json
{"next_continuation_token": "1_0_5f2a9c1e",
 "channel_status": {"database_name": "DB", "schema_name": "PUBLIC", "pipe_name": "T-STREAMING",
   "channel_name": "CH", "channel_status_code": "SUCCESS", "last_committed_offset_token": null,
   "created_on_ms": 1798057081224, "rows_inserted": 0, "rows_parsed": 0, "rows_error_count": 0,
   "last_error_offset_upper_bound": null, "last_error_message": null, "last_error_timestamp": null,
   "last_error_timestamp_ms": null, "snowflake_avg_processing_latency_ms": 0}}
```

Opening a channel again keeps its counts and its committed offset token and ends every continuation token issued
before. The open runs the pipe's load for no rows, so a role that may not write the table, or a pipe whose SELECT no
longer compiles, is refused here. `last_error_timestamp` is ISO-8601 text; `last_error_timestamp_ms` is the same
instant as the SDK reads it.

### `POST /v2/streaming/data/databases/{db}/schemas/{schema}/pipes/{pipe}/channels/{channel}/rows`

Appends a batch: an NDJSON body (`Content-Type: application/x-ndjson`), one JSON object a line, at most 4 MB as
sent, optionally with `Content-Encoding: gzip` or `zstd`. Query parameters: `continuationToken` (required),
`offsetToken`, or `startOffsetToken` and `endOffsetToken` (the end token is the one committed), `requestId`.
Answers `{"next_continuation_token": "…"}`.

A continuation token is good for one batch. A batch sent again under the same `requestId` and the token it was
first sent under — a client's retry of a request whose answer it did not get — is answered as it was and loaded
once.

### `POST /v2/streaming/data/databases/{db}/schemas/{schema}/tables/{table}/rows` and `…/pipes/{pipe}/channels/ELASTIC/rows`

The Elastic Channel: rows for a table's default pipe, or for a pipe, without an open, a continuation token or an
offset token (a request carrying one is a `400`). Answers `{"message": "OK"}`. Its status is read under the channel
name `ELASTIC`.

### `POST /v2/streaming/databases/{db}/schemas/{schema}/pipes/{pipe}:bulk-channel-status`

Body `{"channel_names": ["CH", …]}`; answers `{"channel_statuses": {"CH": {…}}}` with the status object above
(without `created_on_ms` being special), under each name as it was asked. A channel nobody opened is left out.

### `DELETE /v2/streaming/databases/{db}/schemas/{schema}/pipes/{pipe}/channels/{channel}`

Drops the channel and what is kept for it. Answers `{"last_committed_offset_token": …}`, which the SDK reads.

### Refusals

| Status | `code` | When |
| --- | --- | --- |
| 409 | `STALE_CONTINUATION_TOKEN_SEQUENCER` | the channel was opened again since the token was issued |
| 409 | `ERR_CHANNEL_HAS_INVALID_ROW_SEQUENCER` | the token is not the one the channel's last answer issued |
| 404 | `ERR_PIPE_DOES_NOT_EXIST_OR_NOT_AUTHORIZED` | no such pipe for the role |
| 404 | `ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED` | no such table for the role (403 where the role sees the table and may not write it) |
| 404 | `ERR_CHANNEL_DOES_NOT_EXIST_OR_IS_NOT_AUTHORIZED` | the channel was never opened, or was dropped |
| 400 | `ERR_INVALID_REQUEST` | a missing or unreadable token, an empty batch, an unreadable body |
| 400 | `ERR_PIPE_NOT_STREAMING`, `ERR_PIPE_STATEMENT_FAILED` | the pipe loads from a stage; the pipe's load is refused by the engine |
| 413 | `ERR_PAYLOAD_TOO_LARGE` | a batch over 4 MB |
| 415 | `ERR_UNSUPPORTED_CONTENT_ENCODING` | an encoding other than gzip or zstd |
| 401 | `390100` | the server asks for a sign-in and the request carries none |
| 403 | `390189` | a role the user may not take |

Only the first code and its sentence are Snowflake's own, from its documentation; the other pairs of status and
code are Frostlake's choice. A channel whose pipe or table went away shows the refusal's code as its
`channel_status_code` until it is opened again.

## Who a request runs as

As for the server's other endpoints ([http-api.md](http-api.md#authentication)): by default nothing is checked and
every request runs as the engine's own user, whatever its `Authorization` carries — a key-pair JWT, a scoped
token, or nothing. The role is the one the token asks for: the `scp` claim `session:role:<role>` of a JWT, or the
role in the scope of the token exchange; without one the user's default role stands.

With `http.authentication=password` a request names a user and the user's password in `Authorization: Basic`, or
carries a scoped token such a request exchanged. A key pair is not judged, so a JWT opens nothing there and the SDK,
which signs in with a key pair, cannot connect.

## Channels across a restart

With a data directory (`--data <dir>`, see `docs/persistence.md`) or the write-ahead log alone
(`durability.walEnabled=true`) each channel is kept in `streaming-channels.json` in the
data directory, written as every open, batch and drop ends. A server that starts again finds every channel as it
was: committed offset token, counts, last error, and the continuation token of its next batch. The file is written
after the batch's rows are committed; a server killed between the two has the rows and the offset token of the batch
before, and a client that opens the channel again sends that batch again. Without the log — snapshot persistence
included — channels live as long as the server does.

A channel of a table's default pipe goes with its table: opened again after the table was dropped and created anew, or
replaced, it starts without an offset token and with its counts at zero. A batch sent under a continuation token issued
before still loads, and an `UNDROP` or a rename brings the table back with its channels.

`SHOW CHANNELS [LIKE …] [IN ACCOUNT | DATABASE | SCHEMA | TABLE | PIPE …]` lists the channels of the server the
statement runs on: a default pipe's under its table (`parent_domain` `TABLE`), any other under its pipe. It lists those
whose table or pipe is there and seen by the role.

## The Java SDK

`com.snowflake:snowpipe-streaming` (tested: 1.9.0) writes to Frostlake unchanged:

```java
Properties props = new Properties();
props.setProperty("url", "https://127.0.0.1:18443");   // the server's http.tls.port
props.setProperty("account", "frostlake");
props.setProperty("user", "ANY_USER");
props.setProperty("private_key", pkcs8Base64);          // any RSA key: it is not judged
SnowflakeStreamingIngestClient client = SnowflakeStreamingIngestClientFactory
    .tableBuilder("my-client", "MY_DB", "PUBLIC", "MY_TABLE").setProperties(props).build();
SnowflakeStreamingIngestChannel channel = client.openChannel("my-channel").getChannel();
channel.appendRows(rows, firstOffsetToken, lastOffsetToken);
client.waitForFlush(Duration.ofMinutes(1)).get();
```

What it needs:

- **HTTPS.** The SDK refuses a plain `http://` endpoint: configure `http.tls.port` and a keystore. It trusts the
  machine's certificate store and the file `SSL_CERT_FILE` names, so export the server's certificate as PEM and start
  the client's JVM with `SSL_CERT_FILE=/path/to/cert.pem`. The certificate must not be a CA certificate (`keytool
  -genkeypair` without a `BasicConstraints` extension makes a suitable one) and must name the host in the URL.
- **A URL the SDK takes.** It takes a host of at least three labels, so `https://localhost:18443` is refused as
  `Invalid account url format`; an IP address (`https://127.0.0.1:18443`) or a full name is taken.

Beyond the documented API the SDK makes four calls, served as they were observed (Snowflake does not document
them):

- `POST …/pipes/{pipe}:pipe-info` as the client starts, answered with a file location (`rowset_stage_location`,
  `durable_stage_location`: an S3 location whose `storage_endpoint` is this server), a 256-bit key
  (`encryption_info`) and `parameter_overrides.binary_input_format`.
- `PUT /frostlake-streaming-files/{prefix}/{file}` — an S3 `PutObject`. Once it buffers more than about a megabyte
  the SDK stops sending rows and writes each batch as a zstd-compressed NDJSON file, encrypted with AES-256 in
  counter mode under the pipe's key. The file is kept in memory until it is loaded, a quarter of an hour at most.
  The files held together take at most a quarter of the heap (64 MB at least): an upload past that is answered
  `503 SlowDown`, as an object store answers a client it asks to slow down.
  The request's signature is not judged; a file is taken only under a prefix `pipe-info` handed out.
- `POST …/channels/{channel}/filebuffer?continuationToken=…` — names the files' pieces (path, length, offset tokens,
  key id, initial counter) in place of the rows; loaded as the same batch of rows would be.
- `POST /telemetry/send/sessionless` — the SDK's own metrics, taken and dropped.

The SDK gives a request thirty seconds and then sends it again under the same `requestId`; the repeat is answered
once the first has committed, and loads nothing twice.
