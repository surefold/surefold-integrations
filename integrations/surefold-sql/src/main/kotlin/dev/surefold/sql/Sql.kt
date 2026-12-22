package dev.surefold.sql

/**
 * Rewritten by the compiler plugin into a prepared statement. [scope] is a constant, or left out for the module's
 * default (see [Scope]): tenant statements gain the plugin's tenant predicate, and [Scope.Unscoped] leaves the text
 * alone. An `on conflict do update` gains it as well, so an upsert that meets another tenant's row changes nothing and
 * returns no row. A [SqlTable] hole names the statement's table at run time, after `from`, `join`, `into` or `update`
 * or in `null::`. In a tenant statement that table gains the predicate too, unless it is one the module's catalog,
 * loaded by [QueryRegistry.loadInstalled], lists as untenanted; writing into one needs [Scope.Unscoped]. An insert's
 * select into a tenant table gets the tenant as its first column, so its `order by`, `group by` and `distinct on` name
 * columns and do not number them. Reaching this function throws before any prepare.
 */
fun sql(text: String, scope: Scope? = null): Frag = text.run { scope.run { unrewritten() } }

/** [id] is the metric name when it must outlive a rename. It is a constant matching `[a-z0-9.#]+`. */
fun sql(id: String, text: String, scope: Scope? = null): Frag =
    id.run { text.run { scope.run { unrewritten() } } }

/** The plugin supplies the row codec. A call that was not rewritten throws before any prepare. */
fun <R> Frag.query(): Query<R> = unrewritten()

/** The plugin supplies the row codec for the `returning` list. */
fun <R> Frag.returning(): Query<R> = unrewritten()

/**
 * A call the plugin did not rewrite. The throw is that call's contract: it happens before `prepareStatement`.
 */
private fun <A> unrewritten(): A = error("sql() was not rewritten by the surefold-sql compiler plugin")
