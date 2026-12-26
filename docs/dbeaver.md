# Frostlake in DBeaver

Frostlake ships one JDBC driver and five optional function/runtime modules. Which modules are
available to a query depends entirely on **which JVM's classpath they are on** — and that is decided
by the JDBC URL you connect with, because two of the three URL forms run the engine inside DBeaver
itself.

| URL form | Where the engine runs | Where the module jars go |
| --- | --- | --- |
| `jdbc:frostlake:file:<dir>` | inside DBeaver | DBeaver's **driver libraries** |
| `jdbc:frostlake:direct:<name>` | inside DBeaver | DBeaver's **driver libraries** |
| `jdbc:frostlake://host:port/db` | in the HTTP server | the **server's** classpath |
| `jdbc:snowflake://host:port/?account=…` | in the HTTP server | the **server's** classpath |

Get that one table right and everything else follows.

---

## Option A — embedded (recommended for a single user)

The engine runs inside DBeaver, so DBeaver needs every jar. Nothing to start, nothing to keep running.

### 1. Get the jars

If you just want to use Frostlake, download a released build — no checkout, no compile, only
Maven and a network connection:

```bash
./data/download-driver-bundle.sh ~/frostlake-driver geo rt-js
```

Each module's version is resolved from Maven Central independently, so one that releases on its own
schedule still lands on its own latest release. Pin them all with `FROSTLAKE_VERSION=0.0.5`. A module
that has not been published yet is named in the output rather than failing the run — build that one
from source instead.

If you are working on Frostlake itself, or want a module that is not released, build from the tree:

```bash
cd frostlake
./data/build-driver-bundle.sh ~/frostlake-driver geo ai rt-js rt-py
```

Name only the modules you want — each one costs disk and startup time:

| Bundle | Jars | Size |
| --- | --- | --- |
| engine only | 13 | 8.3 MB |
| `geo ai` | 15 | 8.4 MB |
| `geo ai rt-js` | 25 | 70 MB |
| `geo ai rt-js rt-py` | 36 | 196 MB |

`rt-py` is by far the largest — GraalPy's `python-language` jar alone is ~98 MB. Leave it out unless
you actually write Python UDFs.

### 2. Register the driver

**Database → Driver Manager → New**

- **Driver Name**: `Frostlake`
- **Class Name**: `dev.frostlake.jdbc.DatabaseDriver`
- **URL Template**: `jdbc:frostlake:file:{file}`
- **Default Port**: leave blank
- **Libraries** tab → **Add Folder** → `~/frostlake-driver`

Add the *folder*, not the individual jars — that way a rebuilt bundle is picked up without re-adding
anything, and the folder itself lands on the classpath so a `frostlake.properties` dropped beside the
jars is found.

Untick **"Use Java-based property provider"** if DBeaver offers it; the driver reads its own
configuration.

### 3. Connect

**Database → New Database Connection → Frostlake**, then a URL:

```
jdbc:frostlake:file:/home/you/frostlake-data
```

That directory holds the persisted catalog and data (WAL-durable; add `?wal=false` for
snapshot-only; [persistence.md](persistence.md) has the rest). Use `jdbc:frostlake:direct:scratch` instead for a throwaway in-memory database that
lives as long as DBeaver does.

Leave user and password empty.

### 4. Check the modules loaded

```sql
CREATE DATABASE IF NOT EXISTS demo;
USE DATABASE demo;
USE SCHEMA PUBLIC;

-- frostlake-geo
SELECT ST_DISTANCE(ST_MAKEPOINT(0,0), ST_MAKEPOINT(1,1));        -- 157249.628…

-- frostlake-rt-js
CREATE OR REPLACE FUNCTION js_double(x INTEGER) RETURNS INTEGER
  LANGUAGE JAVASCRIPT AS 'return X * 2;';
SELECT js_double(21);                                             -- 42

-- frostlake-rt-py
CREATE OR REPLACE FUNCTION py_shout(s VARCHAR) RETURNS VARCHAR
  LANGUAGE PYTHON RUNTIME_VERSION = '3.11' HANDLER = 'go' AS $$
def go(s):
    return s.upper()
$$;
SELECT py_shout('hello');                                         -- HELLO

-- frostlake-ai (this one needs no model server)
SELECT SNOWFLAKE.CORTEX.COUNT_TOKENS('m', 'hello there, world');  -- 4
```

A missing module is a **call-time** error naming the fix, not a startup failure — `CREATE FUNCTION …
LANGUAGE JAVASCRIPT` succeeds without `rt-js`, and only invoking it says:

```
LANGUAGE JAVASCRIPT is not available: add dev.frostlake:frostlake-rt-js to the classpath
```

---

## Option B — HTTP server (recommended for a shared instance)

The engine runs in its own JVM, so **DBeaver needs only the driver**: the engine-only bundle, 13 jars
and 8.3 MB, with no GraalVM in sight. Everyone connecting shares one catalog.

### 1. Start the server with the modules on its classpath

```bash
cd frostlake
./data/build-driver-bundle.sh ~/frostlake-server geo ai rt-js rt-py

java -Dpolyglot.engine.WarnInterpreterOnly=false \
     -cp "$HOME/frostlake-server/*" \
     dev.frostlake.http.DatabaseHttpServer 18082
```

(`data/start-http-server.sh` runs the server through `mvn exec:java` off the engine module alone, so
it will **not** see the optional modules. Use the `java -cp` form above when you want them.)

### 2. Register the driver in DBeaver

Same as Option A, but build the client bundle with no modules at all — the driver talks HTTP and never
loads them:

```bash
./data/build-driver-bundle.sh ~/frostlake-client
```

- **URL Template**: `jdbc:frostlake://{host}:{port}/{database}`
- **Default Port**: `18082`

### 3. Connect

```
jdbc:frostlake://localhost:18082/demo
```

Every module on the server is now usable from DBeaver even though its jars are nowhere near it.

The server ends a session that has been idle for four hours (`http.session.idleTimeoutMinutes`), as Snowflake does.
To keep a DBeaver connection's session for as long as the connection stays open, set the driver property
`CLIENT_SESSION_KEEP_ALIVE` to `true`: the driver then sends a heartbeat every hour, or every
`CLIENT_SESSION_KEEP_ALIVE_HEARTBEAT_FREQUENCY` seconds.

---

## Option C — DBeaver's built-in Snowflake connection (Snowflake's JDBC driver)

The HTTP server also speaks the protocol of Snowflake's own JDBC driver, so DBeaver's stock **Snowflake** connection
type works against it with no Frostlake jar in DBeaver at all. Start the server as in Option B, then pick
**Snowflake** in DBeaver's new-connection wizard.

### Plain HTTP

Switch the connection to **URL** mode and use:

```
jdbc:snowflake://127.0.0.1:18082/?account=frostlake&ssl=off&disablePlatformDetection=true
```

- `ssl=off` is required on the plain port. Without it the driver speaks HTTPS to a port that speaks HTTP, gets no
  answer to its handshake, and retries until its login timeout - **Test Connection appears stuck for minutes**.
  DBeaver's host/port form builds its URL without it, so with the form, add the driver property `ssl` = `off` on
  the **Driver properties** tab.
- `account` can be any name; the driver requires one.
- User and password can be anything unless the server requires sign-in.
- `disablePlatformDetection=true` is optional: it spares the driver the cloud-metadata lookups (169.254.169.254
  and the like) it makes at every connect, about 3 seconds.
- Database, schema, role and warehouse go in DBeaver's fields or as `&db=…&schema=…&role=…&warehouse=…`; they are
  applied as `USE` statements, so each must exist.

### HTTPS with a self-signed certificate

1. Make a keystore holding a key and a certificate for the name clients will use:

   ```
   keytool -genkeypair -alias frostlake -keyalg RSA -keysize 2048 -validity 825 \
     -dname "CN=localhost" -ext "SAN=dns:localhost,ip:127.0.0.1" \
     -storetype PKCS12 -keystore server.p12 -storepass changeit
   ```

2. Turn the HTTPS listener on in `frostlake.properties`; it serves every endpoint the plain port serves, beside it:

   ```properties
   http.tls.port=18443
   http.tls.keystore=/path/to/server.p12
   http.tls.keystorePassword=changeit
   ```

3. Make DBeaver trust the certificate. Export it and put it in a trust store:

   ```
   keytool -exportcert -alias frostlake -keystore server.p12 -storepass changeit -rfc -file server.crt
   keytool -importcert -noprompt -alias frostlake -file server.crt \
     -storetype PKCS12 -keystore trust.p12 -storepass changeit
   ```

   then add to `dbeaver.ini`, after `-vmargs`:

   ```
   -Djavax.net.ssl.trustStore=/path/to/trust.p12
   -Djavax.net.ssl.trustStorePassword=changeit
   ```

   (or import `server.crt` into the trust store of the Java runtime DBeaver runs on).

4. Connect by the name the certificate carries, without `ssl=off`:

   ```
   jdbc:snowflake://localhost:18443/?account=frostlake&disableOCSPChecks=true&disablePlatformDetection=true
   ```

   `disableOCSPChecks=true` spares the driver the revocation check a self-signed certificate cannot answer.

### HTTPS with a certificate for your own domain

A certificate from a public authority needs no trust-store step in DBeaver. With a domain whose DNS you control, a
free one from Let's Encrypt is issued over the DNS challenge, so the server need not be reachable from the internet:

1. Point a name at the server, e.g. an A record `db.example.com` → its address (`127.0.0.1` works for a server on
   the same machine).
2. Issue the certificate with the DNS challenge, e.g. `certbot certonly --dns-route53 -d db.example.com` (or the
   plugin for your DNS provider, or `acme.sh`).
3. Convert it to the PKCS12 keystore the server reads, and point `http.tls.keystore` at it:

   ```
   openssl pkcs12 -export -in fullchain.pem -inkey privkey.pem \
     -out server.p12 -name frostlake -passout pass:changeit
   ```

4. Connect with `jdbc:snowflake://db.example.com:18443/?account=frostlake&disablePlatformDetection=true`.

The certificate lasts 90 days: renew it with certbot's timer and rebuild `server.p12` (and restart the server)
after each renewal. Keep the private key on servers you run - a key shipped in an image, a release or a
repository lets anyone impersonate that name, and gets the certificate revoked. If the driver's revocation check
fails, add `disableOCSPChecks=true`.

---

## Configuring the modules

Two knobs matter, and both are read the same way: **system property first, then
`frostlake.properties`** — looked for in the working directory, then `~/.frostlake/`, then the
classpath.

For **Option A** the working directory is DBeaver's own install directory, which is no place for your
configuration. Use either of:

**`~/.frostlake/frostlake.properties`** — the tidy choice, and picked up by both the engine and the AI
pack:

```properties
# Cortex AI -> your local Ollama
ai.ollama.url=http://localhost:11434
ai.ollama.model=llama3.2
ai.ollama.embedModel=nomic-embed-text
ai.ollama.timeoutMs=60000

# GraalPy venv whose packages (numpy, pandas, …) Python UDFs may import
python.venv=/opt/graalpy-packages/venv
```

**`dbeaver.ini`** — a `-D` per setting, which beats any file:

```
-Dai.ollama.model=llama3.2
-Dpolyglot.engine.WarnInterpreterOnly=false
```

Add them after the `-vmargs` line. `WarnInterpreterOnly` only silences a GraalVM notice on a stock
JDK; leave it out if you would rather see it.

For **Option B**, configuration belongs to the server: run it from a directory holding
`frostlake.properties`, or pass `-D` flags on its command line. DBeaver needs none of it.

A Python UDF that imports numpy or pandas needs a GraalPy venv — see
`graalpy-packages/README-frostlake.md`. Point at it with `python.venv` above, or per-connection:

```
jdbc:frostlake:file:/home/you/frostlake-data?venv=%2Fopt%2Fgraalpy-packages%2Fvenv
```

(the path is URL-encoded).

---

## Troubleshooting

**Test Connection hangs with DBeaver's Snowflake connection** — the URL has no `ssl=off` while the port is the
server's plain HTTP one, so the driver waits for a TLS handshake that never comes. Add `ssl=off` (URL or driver
property), or connect to the HTTPS port (see Option C).

**`PKIX path building failed`** — the server's certificate is not one DBeaver's Java trusts. Add it to a trust
store DBeaver reads (Option C, *HTTPS with a self-signed certificate*, step 3), or use a certificate from a public
authority.

**`ClassNotFoundException: dev.frostlake.jdbc.DatabaseDriver`** — the driver jar is not in the
library list. Re-add the bundle folder.

**`Unknown function: ST_DISTANCE` / `SNOWFLAKE.CORTEX.SENTIMENT`** — that module is not on the
classpath of the JVM running the engine. For a `file:`/`direct:` URL, rebuild the bundle with the
module named. For a `//host:port` URL, restart the *server* with it.

**`LANGUAGE PYTHON is not available: add dev.frostlake:frostlake-rt-py to the classpath`** — the same
thing, said by the language-runtime SPI.

**`Cannot reach the model server at http://localhost:11434`** — the Cortex functions resolved and
tried to run. Start Ollama and `ollama pull` the model named by `ai.ollama.model`; everything except
the model-backed functions works without it.

**`ModuleNotFoundError: No module named 'numpy'`** — GraalPy is running without a venv. Set
`python.venv`.

**Slow first connection with `rt-py`** — GraalPy initialises on first use. It is a one-off per DBeaver
session.

**`The server no longer holds session …` (SQLState 08003)** — over the HTTP server, the connection sat idle
past the server's 30-minute session limit, or the server restarted, while its session held something a new one
would not: an open transaction, or a USE, SET or ALTER SESSION run in the editor. The statement did not run. Run
it again and it goes to a new session on the connection's own database and schema; repeat the USE or SET first if
it depends on one. A session that held nothing is replaced without a word, and a schema picked in DBeaver's
navigator is put back on the new session too.

**"Data directory … is open in another Frostlake process"** — a `file:` directory takes one process at
a time. Close the other client, or give DBeaver its own directory; the message names the holding
process id. Opening many DBeaver tabs on one directory is fine — they share a single engine and a
single lock.

The lock is an OS lock on `frostlake.lock`, which the kernel releases when its holder ends *however* it
ends, so force-quitting DBeaver no longer leaves a directory stuck. The file itself stays in the
directory, empty while nobody has it open; it is harmless and never needs deleting by hand.
