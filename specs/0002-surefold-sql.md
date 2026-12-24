# 0002 — surefold-sql: typed SQL from Doorlist

## Problem

Doorlist wrote a typed SQL library for itself: `sql("...")` calls that a Kotlin compiler plugin rewrites at compile
time into prepared statements, with row codecs, a query catalog and SQLSTATE mapping (Doorlist specs 0086, 0087).
About 3,750 lines across two modules, `:sql` (runtime) and `:sql-plugin` (compiler plugin). Neither imports anything
else from Doorlist, but both are named for it and hard-code its tenancy: every tenant-scoped statement gains
`tenant_id = doorlist.current_tenant()`. Any other Surefold user wanting typed SQL has to copy the code.

## Not doing

- No new SQL features, dialects or codecs. The code moves as it is, apart from the renames and the one option below.
- No Gradle plugin. Users wire the compiler plugin through `kotlinCompilerPluginClasspath`, as Doorlist does today.
- No Doorlist change in this repository. Doorlist switching to the artifact is a Doorlist spec of its own.
- No Central release (AGENTS.md); snapshots only.

## Shape

Two modules under `integrations/`:

- `surefold-sql`: runtime. Depends on `surefold` and `surefold-stream` only; JDBC is the JDK's.
- `surefold-sql-plugin`: compiler plugin. Its one outside library is `kotlin-compiler-embeddable` (compileOnly).

Renames: package `doorlist.sql` → `dev.surefold.sql`, plugin id `doorlist.sql` → `dev.surefold.sql`, catalog resource
`META-INF/doorlist/sql.catalog` → `META-INF/surefold/sql.catalog`, the "not rewritten" message names surefold.

Tenant splicing becomes two plugin options, set together or not at all. Without them, no statement is spliced and an
omitted scope means `Scope.Unscoped`:

```kotlin
// build.gradle.kts of a user that wants Doorlist's behaviour
dependencies {
    implementation("dev.surefold:surefold-sql:$surefoldIntegrations")
    add("kotlinCompilerPluginClasspath", "dev.surefold:surefold-sql-plugin:$surefoldIntegrations")
}
kotlin.compilerOptions.freeCompilerArgs.addAll(
    "-P", "plugin:dev.surefold.sql:tenantColumn=tenant_id",
    "-P", "plugin:dev.surefold.sql:tenantPredicate=doorlist.current_tenant()",
)
```

```kotlin
// main code, unchanged apart from the import
import dev.surefold.sql.*
val rows = sql("select id, name from venue where id = ?").query<Venue>()
```

## Why this shape

Options rather than an interface: the splice happens at compile time, so the column and predicate must be known to the
compiler, and plugin options are the plugin's existing way to take settings (`catalog`, `names`, `dialect`). The
alternative, dropping tenant splicing and leaving isolation to callers, was rejected by the owner (20 November 2026):
it is the library's main safety property for Doorlist. A dialect without tenant support (`standard`) still refuses
tenant scope, as today.

## Stack

Below the stack: core and this repository build with Kotlin 2.4.21, Doorlist's version (2.5.0 since
December 2026; see the amendment below), since a compiler plugin
loads only into the compiler it was built against (surefold/surefold-core#1119, surefold/surefold-integrations#14).

- [ ] **`sql/move`** — `surefold-sql` and `surefold-sql-plugin` with their tests, renamed, catalog path changed,
      still splicing the fixed Doorlist predicate. One entry, not two: the runtime's tests need the plugin to
      rewrite their `sql()` calls (owner, 20 November 2026). Functions over this repository's detekt limits are
      split rather than suppressed.
      Done when: `./gradlew :surefold-sql:build :surefold-sql-plugin:build` is green with the moved suites.
- [ ] **`sql/tenant-options`** — `tenantColumn` and `tenantPredicate` options replace the hard-coded strings;
      `Scope.Platform` becomes `Scope.Unscoped`, the default when no tenant options are set.
      Done when: plugin stories cover both options set, neither set, one set (error), and `Scope.Tenant` with neither
      set (error), each checking the compiled text or diagnostic.

`sql/move` runs far past ~200 lines because it is a move; the reviewable part is the diff against Doorlist's copy.

## Kotlin 2.5 amendment (approved by the owner, 14 December 2026)

Kotlin 2.5.0 compiles a `when` differently, and the plugin's `when` rewrite failed on two shapes.
Both fixes merged before this amendment was written; it records them so the spec matches the code.

1. **A branch that cannot complete is left as it is.** 2.4 ended an exhaustive enum `when` with a call to
   `noWhenBranchMatchedException`, which the plugin matched by name. 2.5 emits a plain `throw`, so the plugin found
   a branch with no statement and failed with "the statement was not rewritten". Now any branch that is an `IrThrow`
   or has type `Nothing` counts as the exhaustive else and is kept unrewritten. surefold/surefold-integrations#26.
2. **A rewritten `when` takes its type from a branch that yields a statement.** The type came from the first branch,
   so a `when` whose first branch throws was typed `Nothing` and failed at run time. Now it comes from the first
   branch that is not an exhaustive else. surefold/surefold-integrations#27.

Not doing: nothing else in the rewrite changes. The plugin is built for 2.5.0 only, since a compiler plugin loads
only into the compiler it was built against.

Done when: `BranchSuite` covers an exhaustive enum `when`, an `error(...)` else branch, and a throwing first
branch, the last one invoking the compiled method. That is already true on `main` at 9486645.

## Several catalogs amendment (Doorlist spec 0210, stage 2, approved by its owner)

Doorlist is splitting its store into Gradle modules, so one process now loads several `sql.catalog` files.

1. **One id in two catalogs is refused at start, naming the id**, even when the SQL is the same: telemetry would
   count one module's statement as the other's. `loadInstalled` answers `query id <id> is in two catalogs`.
2. **The registry holds at most 4,000 entries in a process.** Each id is a metric label. The plugin allows one catalog
   the same 4,000 (2,000 until 24 December 2026): only the total bounds the labels, and the lower figure stopped a
   module from compiling while its process had room.

Not doing: no change to the catalog format, the plugin or `QueryRegistry.load`'s rule for different SQL under one id.

Done when: `SqlRuntimeSuite` covers both refusals, and loading the same catalogs twice still succeeds.

## Acceptance

```bash
./gradlew spotlessApply && ./gradlew build
```

Then, in Doorlist (its own spec), the full build green against the published snapshot with the two options set.

## Open questions

All answered by the owner, 20 November 2026, taking the drafted recommendations:

1. **Default scope with no tenant options.** An omitted scope means unscoped; an explicit `Scope.Tenant` is a compile
   error.
2. **Rename `Scope.Platform`.** It becomes `Scope.Unscoped`, in `sql/tenant-options`. Doorlist renames at switch-over.
3. **Both options or one.** Both are required together: a column without a predicate, or the reverse, is an error.
4. **History.** A plain copy, with a note linking Doorlist specs 0086 and 0087. No `git filter-repo`.
5. **Module folder.** `integrations/`, beside `surefold-jdbc-otel`.
