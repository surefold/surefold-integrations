# 0004 — surefold-sql: a table chosen at run time

## Problem

`sql(...)` splices only constant identifiers (`ident("orders")`); a table name held in a value fails to compile
("a spliced identifier is not a constant"). Code that walks many tables, choosing each one from the database catalogue, has
no typed way to write its statements. Doorlist's tenant restore (copy and diff every tenant table), its
cross-tenant probe (read one row from each table) and its migrations fall back to raw JDBC strings
(`Tx.query`/`update(sql: String, vararg)`). Those statements get no query id, no catalog entry and no tenant splice,
and because the raw-string helper has to exist for them, ordinary code keeps using it too. Doorlist wants to delete the helper.

## Not doing

- No runtime column names, schema names or other identifiers. Only a table, in a table position.
- No lists bound as values: `PostgresCodecs.strings`/`uuids` already bind `= any(?)`.
- No query builder and no change to how fixed statements are written or spliced.
- No Doorlist change here; Doorlist moves onto this in a spec of its own.

## Shape

A table name is a value of its own type, minted only through a check, and accepted only where the statement
names a table:

```kotlin
// A checked table name: a plain or schema-qualified identifier, never quoted text from a request.
val table: SqlTable = SqlTable.of("bookings").bind()          // Either<SqlFailure, SqlTable>

// One declared statement, one query id, whatever table it runs against.
sql("select to_jsonb(t)::text as row from $table t limit 1").query<RowJson>().optional(tx)
sql("insert into $table select * from jsonb_populate_record(null::$table, ?::jsonb)", rowJson).update(tx)
```

- The plugin accepts a `SqlTable` hole only after `from`, `join`, `into`, `update` and in `null::$table`. Anywhere else it is a compile error.
- **Tenant splice.** The plugin emits the statement as a template with a table slot. At run time the table is
  written in quoted form (`"public"."bookings"`). The tenant predicate is added for that slot unless the table is in
  the plugin's `untenantedTable` list, the same rule fixed statements follow. `Scope.Unscoped` skips it, as today.
- **Catalog.** The catalog stores the template under one id, with the slot marked (`{table}`). Telemetry and
  `QueryRegistry` key the statement by id, never by the expanded text. The table name is never a metric label.
- `SqlTable.of` refuses an empty name, more than one dot, or any character outside `[A-Za-z0-9_]`, and folds case
  as Postgres does. It doesn't check the table exists: the statement fails with the database's error.

## Why this shape

The alternative is a closed set known at compile time: `oneOf(table, TENANT_TABLES)`, which the plugin would expand
into one statement per table. Every expansion would be checked when the code compiles. But a restore over ~285
tables would emit thousands of catalog entries, past the plugin's limit of 2,000 per catalog, and the set would
have to be kept in step with the schema by hand. The runtime type keeps one id per statement and the tenant splice,
and trades away only the compile-time check that the table exists, which the database makes anyway.
Recommended: the runtime type.

## Stack

- [ ] **`sql/table-type`**: `SqlTable` with `of`, quoting and its refusals; a `Bind` that writes no placeholder.
      Done when: `SqlTableSuite` covers valid, schema-qualified, mixed-case and each refused form.
- [ ] **`sql/table-hole`**: the plugin accepts a `SqlTable` hole in the table positions and refuses it elsewhere;
      `Frag` expands the slot at execution; the catalog stores the marked template.
      Done when: plugin stories check the compiled template, each refused position's diagnostic, and a statement
      run against two tables keeps one query id.
- [ ] **`sql/table-tenant`**: the tenant predicate is added at run time for a table slot, skipped for an
      untenanted table and for `Scope.Unscoped`.
      Done when: stories prove the spliced text for a tenant table, an untenanted one and an unscoped statement,
      and that an insert into a tenant table gains the tenant column first.

## Acceptance

```bash
./gradlew spotlessApply && ./gradlew :surefold-sql:build :surefold-sql-plugin:build
```

## Open questions

1. **Where does the run time learn the untenanted list?** The plugin knows it as an option. Recommended: the plugin
   writes it into the module's catalog, and `QueryRegistry.loadInstalled` reads it.
2. **Inserts into a run-time table.** The tenant column goes first for a fixed insert. With `insert into $table
   select …`, should the splice add it, or should the statement be refused unless it is `Scope.Unscoped`?
   Recommended: refuse unless unscoped, since a copy carries its own tenant column.
3. **Aliases.** Is the tenant predicate written against the alias (`t.tenant_id`) or the table? Recommended:
   the alias when there is one, as fixed statements do.
4. **Telemetry on the expanded text.** Statements are found by their prepared text today. Recommended: a
   run-time-table statement carries its id on the `Frag` and is never looked up by text.
