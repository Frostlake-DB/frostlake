# Test description format (v1)

Language-neutral, data-only SQL test definitions. A runner in any language (this repo's Java
reference, or a driver repo in JS / Go / PHP / Rust) executes the same files against its transport
and reports the same statuses. Commands, expected values, and expected exceptions are all part of
the description — no test logic lives in code.

**Replay the corpus that ships with the engine under test.** Every expectation records what a current
account answers, and the engine that shipped with a corpus agrees with it; an OLDER engine predates some
of those answers and reports them as failures that are not the driver's. A driver runner reads the
suites from `FL_CORPUS`, so point it at the `engine/src/test/resources/testkit` of the same Frostlake
version as the engine it talks to (`SELECT CURRENT_VERSION()` names it).

## File layout

One suite per `*.json` file:

```json
{
  "suite": "dml",
  "description": "human text",
  "tags": ["dml"],
  "tests": [
    {
      "name": "update-where",
      "tags": ["optional", "extra", "tags"],
      "skip": {"backends": ["http"], "reason": "why"},
      "steps": [
        {"sql": "CREATE TABLE t (id INTEGER, v VARCHAR)"},
        {"sql": "INSERT INTO t VALUES (1,'a'), (2,'b')", "expect": {"updateCount": 2}},
        {"sql": "UPDATE t SET v = 'x' WHERE id = 2", "expect": {"updateCount": 1}},
        {"sql": "SELECT v FROM t WHERE id = 2", "expect": {"value": "x"}},
        {"sql": "SELECT * FROM missing", "expect": {"error": {"messageContains": "does not exist"}}}
      ]
    }
  ]
}
```

## Execution contract

1. **Per-test isolation.** Before each test the runner resets context by executing, in order:
   `ALTER SESSION SET MULTI_STATEMENT_COUNT = 0` · `CREATE OR REPLACE DATABASE test_db` ·
   `USE DATABASE test_db` · `CREATE OR REPLACE SCHEMA test_schema` · `USE SCHEMA test_schema`.
   Every test starts in an empty `test_db.test_schema`, on a session that accepts a script.
   The first statement matters: a request holds **one** statement unless the session or the request
   asks for more, and several cases send a script of two or three. `0` means "any number", which is
   what a test session wants — an exact count would then refuse the single statements around it.
   A runner whose one session serves several cases, a live replay or a runner that opens one session per suite file,
   first puts back what the session opened with: it reads `CURRENT_ROLE()` once when the session opens and, before
   each reset, runs `USE ROLE "<that role>"` and `USE SECONDARY ROLES NONE` (and, against a live account, puts back
   its warehouse). A role a case changes to stays on its session, as on the account, so without the restore the
   later resets run under it, and a `test_db` they create can be beyond the reach of the role the next session
   opens with. A case that reads through a role it changes to therefore runs `USE SECONDARY ROLES ALL` itself,
   before its first `USE ROLE`; Frostlake keeps a session's secondary roles as the account does.
2. **Steps run in order in one session** (session state — USE, variables, open transactions —
   must carry across steps; over HTTP that means reusing the returned `sessionId`).
3. A step with no `expect` must simply succeed. The first failed check stops the test.

## Expectations (`expect`)

| key | meaning |
|---|---|
| `value` | first column of the first row equals this scalar (after normalization); `null` = SQL NULL |
| `rows` | full grid equality; cells are strings or `null`. Unordered by default; `"ordered": true` for ORDER BY results |
| `rowCount` | number of rows returned |
| `columns` | result column names, case-insensitive, in order *(capability `COLUMN_NAMES`)* |
| `updateCount` | DML-affected row count *(capability `UPDATE_COUNT`)* |
| `error` | the statement must fail. Optional fields: `messageContains` (case-insensitive substring), `code`, `sqlState` *(the latter two need capability `ERROR_CODE`)*. `code` is spelled as the SQL REST API spells it, six zero-padded digits (`"001003"`); a runner compares two all-digit codes by value, so a driver that reports the vendor code as the integer `1003` matches it |

**Value normalization** (both sides, before comparing): `null`/empty → `NULL`; booleans
case-insensitive; anything numeric compares as a number rounded to 10 significant digits
(`2` == `2.000000`, `3.500000` == `3.5`); everything else is an exact trimmed string.

The engine's own runner compares more strictly: see [The engine's own runner](#the-engines-own-runner). So an
expectation spells a cell exactly as the account answers it, `3.500000` and not `3.5`, and SQL NULL as `null`, never
as `""` or `"NULL"`, although a runner that normalizes takes either.

**Semi-structured cells.** A VARIANT, OBJECT or ARRAY column's cell is read once before normalizing: a cell
that is a JSON string compares as the string's content (`a`, not `"a"`). Anything else compares as the text the
transport handed over, so an array or object keeps its layout. A query's array or object arrives compact; an
array or object that a Snowflake Scripting `RETURN` answers (a SQL procedure's `CALL`, an anonymous block) arrives
laid out across lines even at `JSON_INDENT = 0`, `{\n"a": 1\n}`, as the account's driver hands it back, and the
suites record it that way.

**Update-count derivation.** Frostlake and Snowflake report DML counts as a result grid
(`number of rows inserted` …). When the transport has no out-of-band count, a runner derives it
from that grid: single row, all columns named `number of …` → count = first cell. A JDBC transport
has one — Snowflake's driver and Frostlake's alike answer a DML or DDL statement with an update
count and no result set — so on those backends the grid of such a statement is not observable, and
a case that reads it skips `jdbc` and `snowflake`.

## Capability model

A backend declares what its transport can express:

| capability | engine | jdbc | http | snowflake |
|---|---|---|---|---|
| `SESSION` | ✓ | ✓ | ✓ (sessionId) | ✓ |
| `COLUMN_NAMES` | ✓ | ✓ | ✓ | ✓ |
| `UPDATE_COUNT` | ✓ | ✓ (update count) | ✓ (derived) | ✓ (update count) |
| `ERROR_CODE` | ✓ | ✓ | ✓ | ✓ |
| `FLOAT_DIGITS` | ✓ | ✓ | ✓ | — (JSON results round a FLOAT) |

A check that needs a missing capability is **not a failure** — the runner records it and emits
`results/missing-apis-<backend>.md`: the list of APIs to add to that transport later. (A driver
whose errors carry only a message leaves `ERROR_CODE` out; the codes are in the test files, so the day its API
exists the checks light up without touching a single test.) `FLOAT_DIGITS` matters only to a runner that compares
a FLOAT to more than 10 digits.

## Statuses

`PASS` · `FAIL` (an expectation mismatched — with step number, detail, and the SQL) ·
`ERROR` (transport/infrastructure problem) · `SKIP` (test's `skip` clause names this backend).

The engine's own runner (`JsonSuiteTest`) keeps a skip honest on its in-process backends: a case skipped on
`engine`, `jdbc` or `http` is replayed on a fresh backend of its own — a new engine, driver connection or server,
so nothing a failing case leaves behind reaches the next case — and reports `SKIP` only while the replay fails.
Attached to a running server with `-Dtestkit.url`, the replay gets only a new session of that server, which keeps
just the session's state apart. A replay that passes is a `FAIL`,
`unexpected pass on <backend>: remove the skip ("<reason>")`: the divergence the skip recorded is gone. A skip on
`snowflake` is never replayed — a live replay costs warehouse time and can leave account state. The `sfjdbc`
backend — Snowflake's driver on Frostlake's endpoint — takes as its own, without a replay, a skip on `http` (the
engine answers it as over HTTP) and one on both `jdbc` and `snowflake` (the driver reads it as over JDBC).

## The engine's own runner

`JsonSuiteTest` is stricter than this contract asks of a driver's runner, so that a wrong expectation is found where
the suites are written. The format of a file and the meaning of its keys are the same for every runner.

**A file is checked before its cases run.** An unknown key, a key given twice, a value of the wrong JSON type, two
cases of one name, rows of different widths or a skip for an unknown backend refuses the suite. So does a case that
checks too little, unless a tag says that this is all it can do:

| tag | the case |
|---|---|
| `runs-only` | has no `expect` at all: it claims only that its statements are accepted, and no later statement could show more |
| `any-refusal` | has an empty `"error": {}`: the statement is refused on the account, in words not known here |

A tag that no longer applies is refused too. A runner that does not know the tags runs these cases like any other.

**A cell compares as text, exactly**: the scale of a number (`14` is not `14.0`), the spaces and the case of a text,
and SQL NULL apart from an empty string and from the word `null`. Column names compare exactly as well. Two kinds of
column have no one spelling across the transports:

- a BOOLEAN compares whatever its case (`true`, `TRUE`);
- a FLOAT compares as a number, to as many digits as the expectation spells and at least 10. Snowflake's driver on JSON
  results rounds a FLOAT, so there, without `FLOAT_DIGITS`, it is always 10.

`value` needs a row to read, and `rows` and `rowCount` need a result set: a statement that answers none fails them.

## Writing a runner in another language (drivers: js, go, php, rust)

A conforming runner is small (~150 lines): parse the JSON, connect through the driver under test,
implement the reset sequence, run steps, apply the normalization rules above, honor capabilities,
and emit the TSV (`suite · test · status · failedStep · detail · ms`). The Java reference
implementation is `src/test/java/dev/frostlake/testkit/` — `JsonSuiteTest` (the runner), `Compare`
(the comparison, without the normalization above), `SuiteFormat` (the check of a file), and one `Backend` per transport (`EngineBackend`, `JdbcBackend`, `HttpBackend`; ~100 lines each)
to copy the shape from.
