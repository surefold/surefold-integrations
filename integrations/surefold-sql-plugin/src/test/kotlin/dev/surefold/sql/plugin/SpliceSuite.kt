package dev.surefold.sql.plugin

import dev.surefold.junit.Suite
import dev.surefold.junit.shouldBe

/** The tenant splice on its own, without compiling a snippet. Each case is the exact text a statement becomes. */
object SpliceSuite : Suite() {
    init {
        test("a subquery in where, exists, a select list, set or array is scoped, at any depth") {
            spliced("select id from a where x = ? and y in (select id from b)") shouldBe
                "select id from a where ${t("a")} and x = ? and y in (select id from b where ${t("b")})"
            spliced("select id from a where exists (select 1 from b where b.a_id = a.id)") shouldBe
                "select id from a where ${t("a")} and exists (select 1 from b where ${t("b")} and b.a_id = a.id)"
            spliced("select id, (select count(*) from b where b.a = a.id) as n from a") shouldBe
                "select id, (select count(*) from b where ${t("b")} and b.a = a.id) as n from a where ${t("a")}"
            spliced("update a set n = (select n from b where b.id = a.id)") shouldBe
                "update a set n = (select n from b where ${t("b")} and b.id = a.id) where ${t("a")}"
            spliced("delete from a where id in (select id from b)") shouldBe
                "delete from a where ${t("a")} and id in (select id from b where ${t("b")})"
            spliced("select id from a where x = any(array(select id from b))") shouldBe
                "select id from a where ${t("a")} and x = any(array(select id from b where ${t("b")}))"
            spliced("select id from a where id in (select id from b where k in (select k from c))") shouldBe
                "select id from a where ${t("a")} and id in (select id from b where ${t("b")} and " +
                "k in (select k from c where ${t("c")}))"
            spliced("insert into a (id) select id from b where id not in (select id from c)") shouldBe
                "insert into a (tenant_id, id) select $CALL, id from b where ${t("b")} and " +
                "id not in (select id from c where ${t("c")})"
        }

        test("a left join is scoped in its on, so its unmatched rows stay") {
            val mixed = "select id from a left join b on b.id = a.id or b.x = 1 join c on c.id = a.id where a.n = ?"
            spliced(mixed) shouldBe
                "select id from a left join b on ${t("b")} and ( b.id = a.id or b.x = 1 ) join c on c.id = a.id " +
                "where ${t("a")} and ${t("c")} and a.n = ?"
            spliced("select id from a left outer join b bb on bb.id = a.id order by id") shouldBe
                "select id from a left outer join b bb on ${t("bb")} and ( bb.id = a.id ) where ${t("a")} order by id"
            spliced("select id from a left join b on b.id = a.id -- note") shouldBe
                "select id from a left join b on ${t("b")} and ( b.id = a.id -- note\n) where ${t("a")}"
            spliced("update a set n = 1 from b left join c on c.id = b.id where b.id = a.id") shouldBe
                "update a set n = 1 from b left join c on ${t("c")} and ( c.id = b.id ) " +
                "where ${t("a")} and ${t("b")} and b.id = a.id"
        }

        test("a top-level or in where stays inside the tenant predicate") {
            spliced("select id from a where x = ? or y = ?") shouldBe
                "select id from a where ${t("a")} and ( x = ? or y = ?)"
            spliced("select id from a join b on b.id = a.id where a.x = ? OR b.y = ?") shouldBe
                "select id from a join b on b.id = a.id where ${t("a")} and ${t("b")} and ( a.x = ? OR b.y = ?)"
            spliced("select id from a where x = ? or y = ? -- note") shouldBe
                "select id from a where ${t("a")} and ( x = ? or y = ? -- note\n)"
            spliced("update a set n = 1 where x = ? or y = ? returning id") shouldBe
                "update a set n = 1 where ${t("a")} and ( x = ? or y = ? ) returning id"
            spliced("update a set n = 1 from b where b.id = a.id or a.x = ?") shouldBe
                "update a set n = 1 from b where ${t("a")} and ${t("b")} and ( b.id = a.id or a.x = ?)"
            spliced("delete from a where x = ? or y = ? returning id") shouldBe
                "delete from a where ${t("a")} and ( x = ? or y = ? ) returning id"
            spliced("insert into a (id) select id from b where x = ? or y = ? on conflict do nothing") shouldBe
                "insert into a (tenant_id, id) select $CALL, id from b where ${t("b")} and ( x = ? or y = ?) " +
                "on conflict do nothing"
        }

        test("a name holding the characters that mark a table slot hides nothing between them") {
            spliced("select id from a where a.\uE000 = 1 or a.\uE001 = 2") shouldBe
                "select id from a where ${t("a")} and ( a.\uE000 = 1 or a.\uE001 = 2)"
        }

        test("the or's parentheses close before each clause that can follow a where") {
            listOf(
                "group by id", "having count(*) > 1", "order by id", "limit 5", "offset 5", "fetch first 5 rows only",
                "for update", "window w as (partition by id)",
            ).forEach { clause ->
                spliced("select id from a where x = ? or y = ? $clause") shouldBe
                    "select id from a where ${t("a")} and ( x = ? or y = ? ) $clause"
            }
            spliced("select id from a where x = ? or y = ? union all select id from b where p = ? or q = ?") shouldBe
                "select id from a where ${t("a")} and ( x = ? or y = ?) union all " +
                "select id from b where ${t("b")} and ( p = ? or q = ?)"
            spliced("select id from a where x is distinct from ? or y = ? order by id") shouldBe
                "select id from a where ${t("a")} and ( x is distinct from ? or y = ? ) order by id"
        }

        test("an or in a subquery or a CTE is closed inside it, and one in parentheses needs no more") {
            val nested = "select id from a where x = ? or id in (select a_id from b where p = ? or q = ?) order by id"
            spliced(nested) shouldBe
                "select id from a where ${t("a")} and ( x = ? or id in (select a_id from b where ${t("b")} and " +
                "( p = ? or q = ?)) ) order by id"
            spliced("select id from a where id in (select a_id from b where p = ? or q = ? limit 1) and x = ?") shouldBe
                "select id from a where ${t("a")} and id in (select a_id from b where ${t("b")} and " +
                "( p = ? or q = ? ) limit 1) and x = ?"
            spliced("with x as (select id from a where p = ? or q = ?) select id from x") shouldBe
                "with x as (select id from a where ${t("a")} and ( p = ? or q = ?)) select id from x"
            spliced("select id from a where (x = ? or y = ?) and z = ?") shouldBe
                "select id from a where ${t("a")} and (x = ? or y = ?) and z = ?"
            spliced("select id from a where x = 'this or that' and z = ?") shouldBe
                "select id from a where ${t("a")} and x = 'this or that' and z = ?"
        }

        test("a refusal quotes the item it cannot name, cut to forty characters") {
            val refusal = "refused: a from or insert target is not a table the plugin can name: "
            spliced("select id from (values (1)) as r(id)") shouldBe "$refusal(values (1)) as r(id)"
            spliced("delete from a using (values (1)) as v(id) where a.id = v.id and a.kind = 'x'") shouldBe
                "$refusal(values (1)) as v(id) where a.id = v.id ..."
        }

        test("a right or full join, or a left join without on, is refused rather than guessed") {
            refused("select id from a right join b on b.id = a.id")
            refused("select id from a full outer join b on b.id = a.id")
            refused("select id from a left join b using (id)")
            refused("select id from a natural left join b")
        }

        test("a CTE is never scoped as a table, in its main statement, a subquery or its own recursion") {
            spliced("with x as (select id from a) select id from b where id in (select id from x)") shouldBe
                "with x as (select id from a where ${t("a")}) select id from b where ${t("b")} and " +
                "id in (select id from x)"
            spliced("with x as (select id from a where id in (select id from b)) select id from x") shouldBe
                "with x as (select id from a where ${t("a")} and id in (select id from b where ${t("b")})) " +
                "select id from x"
            spliced("with recursive x as (select id from a union all select id from x) select id from x") shouldBe
                "with recursive x as (select id from a where ${t("a")} union all select id from x) select id from x"
        }

        test("a set-returning function has no tenant, and its alias and column list are read") {
            val bare = "select 1 from unnest(?) as tag where tag = ?"
            spliced(bare) shouldBe bare
            spliced("select a.id from a where not exists(select 1 from unnest(a.tags) as tag where tag = ?)") shouldBe
                "select a.id from a where ${t("a")} and not exists(select 1 from unnest(a.tags) as tag where tag = ?)"
            spliced("update a set f = (select jsonb_agg(f) from unnest(?::text[]) as x(f)) where id = ?") shouldBe
                "update a set f = (select jsonb_agg(f) from unnest(?::text[]) as x(f)) where ${t("a")} and id = ?"
            spliced("select a.id from a join unnest(?::uuid[]) as w(id) on w.id = a.id") shouldBe
                "select a.id from a join unnest(?::uuid[]) as w(id) on w.id = a.id where ${t("a")}"
        }

        test("a set-returning function with ordinality is read, its numbered column list included") {
            val lines = "jsonb_array_elements(d.lines) with ordinality as e(v, at)"
            spliced("select d.id, e.at from d, $lines") shouldBe "select d.id, e.at from d, $lines where ${t("d")}"
            val keys = "unnest(a.keys) with ordinality k(n, ord)"
            spliced("select a.id from a join $keys on true where k.ord = ?") shouldBe
                "select a.id from a join $keys on true where ${t("a")} and k.ord = ?"
            val inner = "(select jsonb_agg(l.v order by l.n) " +
                "from jsonb_array_elements(r.lines) with ordinality l(v, n))"
            spliced("select $inner from r") shouldBe "select $inner from r where ${t("r")}"
            refused("select id from a with ordinality")
        }

        test("text in comments, string literals and filter clauses is not read as SQL") {
            spliced("select id from a -- from b\nwhere x = ?") shouldBe
                "select id from a -- from b\nwhere ${t("a")} and x = ?"
            spliced("select id from a /* from b */ where x = ?") shouldBe
                "select id from a /* from b */ where ${t("a")} and x = ?"
            spliced("select 'from b' as t from a") shouldBe "select 'from b' as t from a where ${t("a")}"
            spliced("select count(*) filter (where n > 1) from a") shouldBe
                "select count(*) filter (where n > 1) from a where ${t("a")}"
        }

        test("a statement with no where that ends in a line comment is scoped on a line of its own") {
            spliced("select id from a -- all") shouldBe "select id from a -- all\nwhere ${t("a")}"
            spliced("select id from a --") shouldBe "select id from a --\nwhere ${t("a")}"
            spliced("select id from a -- all ") shouldBe "select id from a -- all \nwhere ${t("a")}"
            spliced("select id from a -- it's (all") shouldBe "select id from a -- it's (all\nwhere ${t("a")}"
            spliced("select id from a join b on b.id = a.id -- all") shouldBe
                "select id from a join b on b.id = a.id -- all\nwhere ${t("a")} and ${t("b")}"
            spliced("delete from a -- all") shouldBe "delete from a -- all\nwhere ${t("a")}"
            spliced("delete from a using b -- all") shouldBe
                "delete from a using b -- all\nwhere ${t("a")} and ${t("b")}"
            spliced("update a set n = 1 -- all") shouldBe "update a set n = 1 -- all\nwhere ${t("a")}"
            spliced("update a set n = b.n from b -- all") shouldBe
                "update a set n = b.n from b -- all\nwhere ${t("a")} and ${t("b")}"
        }

        test("a union arm, CTE, subquery or insert's select that ends in a line comment is scoped outside it") {
            spliced("select id from a -- one\nunion select id from b -- two") shouldBe
                "select id from a -- one\nwhere ${t("a")} union select id from b -- two\nwhere ${t("b")}"
            spliced("with x as (select id from a -- one\n) select b.id from b join x on x.id = b.id -- two") shouldBe
                "with x as (select id from a -- one\nwhere ${t("a")}) " +
                "select b.id from b join x on x.id = b.id -- two\nwhere ${t("b")}"
            spliced("with x as (select id from a) delete from b -- all") shouldBe
                "with x as (select id from a where ${t("a")}) delete from b -- all\nwhere ${t("b")}"
            spliced("select id from a where id in (select id from b -- all\n)") shouldBe
                "select id from a where ${t("a")} and id in (select id from b -- all\nwhere ${t("b")})"
            spliced("select id from (select id from b -- one\n) r join a on a.id = r.id -- two") shouldBe
                "select id from (select id from b -- one\nwhere ${t("b")}) r join a on a.id = r.id -- two\n" +
                "where ${t("a")}"
            spliced("insert into a (id) select id from b -- all") shouldBe
                "insert into a (tenant_id, id) select $CALL, id from b -- all\nwhere ${t("b")}"
            spliced("insert into users (id) select user_id from sheets -- all", LISTED) shouldBe
                "insert into users (id) select user_id from sheets -- all\nwhere ${t("sheets")}"
            spliced("insert into users (id) select user_id from sheets -- all\non conflict do nothing", LISTED) shouldBe
                "insert into users (id) select user_id from sheets -- all\nwhere ${t("sheets")}\n" +
                "on conflict do nothing"
        }

        test("dashes in a string, a block comment or a comment that has ended start no new line") {
            spliced("select '--' as t from a") shouldBe "select '--' as t from a where ${t("a")}"
            spliced("select id from a /* -- all */") shouldBe "select id from a /* -- all */ where ${t("a")}"
            spliced("select id -- the key\nfrom a") shouldBe "select id -- the key\nfrom a where ${t("a")}"
            spliced("select id from a -- all\n") shouldBe "select id from a -- all\nwhere ${t("a")}"
            spliced("update a set n = '--'") shouldBe "update a set n = '--' where ${t("a")}"
            spliced("delete from a -- all\nreturning id") shouldBe "delete from a -- all\nwhere ${t("a")} returning id"
        }

        test("a lateral subquery is scoped inside, and its join's on is left as written") {
            val lateral = "select h.id, live.starts from holds h join lateral (select min(rb.booked_from) as starts " +
                "from resource_bookings rb where rb.hold_id = h.id) live on true where h.id = ?"
            spliced(lateral) shouldBe
                "select h.id, live.starts from holds h join lateral (select min(rb.booked_from) as starts " +
                "from resource_bookings rb where ${t("rb")} and rb.hold_id = h.id) live on true " +
                "where ${t("h")} and h.id = ?"
            spliced("select id from a cross join lateral (select id from b where b.a = a.id) l") shouldBe
                "select id from a cross join lateral (select id from b where ${t("b")} and b.a = a.id) l " +
                "where ${t("a")}"
            spliced("select a.id from a, lateral (select n from b where b.a = a.id) l") shouldBe
                "select a.id from a, lateral (select n from b where ${t("b")} and b.a = a.id) l where ${t("a")}"
        }

        test("a left join lateral is scoped inside its subquery and nothing is added to its on") {
            val bare = "select h.id from holds h left join lateral (select rb.x from rb where rb.h = h.id) l on true"
            spliced(bare) shouldBe
                "select h.id from holds h left join lateral (select rb.x from rb where ${t("rb")} and rb.h = h.id) " +
                "l on true where ${t("h")}"
            spliced(
                "select h.id from holds h left join lateral (select min(rb.x) as starts from rb where rb.h = h.id) " +
                    "l on l.starts is not null where h.n = ?",
            ) shouldBe
                "select h.id from holds h left join lateral (select min(rb.x) as starts from rb where ${t("rb")} and " +
                "rb.h = h.id) l on l.starts is not null where ${t("h")} and h.n = ?"
            spliced("select h.id from holds h left join (select id from b) x on x.id = h.id") shouldBe
                "select h.id from holds h left join (select id from b where ${t("b")}) x on x.id = h.id where ${t("h")}"
        }

        test("a derived table is scoped in its own where, before its group by, and with or without an alias") {
            spliced(
                "select h.id, live.starts from holds h join (select rb.hold_id, min(rb.x) as starts " +
                    "from resource_bookings rb group by rb.hold_id) live on live.hold_id = h.id",
            ) shouldBe
                "select h.id, live.starts from holds h join (select rb.hold_id, min(rb.x) as starts " +
                "from resource_bookings rb where ${t("rb")} group by rb.hold_id) live on live.hold_id = h.id " +
                "where ${t("h")}"
            spliced("select id from (select id from a where x = ? or y = ?) as r(id)") shouldBe
                "select id from (select id from a where ${t("a")} and ( x = ? or y = ?)) as r(id)"
            spliced("select n from (select count(*) as n from a having count(*) > 1) r") shouldBe
                "select n from (select count(*) as n from a where ${t("a")} having count(*) > 1) r"
            spliced("select id from (select id from a)") shouldBe
                "select id from (select id from a where ${t("a")})"
            spliced("update a set n = r.n from (select id, n from b) r where r.id = a.id") shouldBe
                "update a set n = r.n from (select id, n from b where ${t("b")}) r where ${t("a")} and r.id = a.id"
            spliced("delete from a using (select id from b) r where r.id = a.id") shouldBe
                "delete from a using (select id from b where ${t("b")}) r where ${t("a")} and r.id = a.id"
        }

        test("nested derived tables are each scoped at their own level, inside exists too") {
            spliced(
                "select h.id from holds h join lateral (select d.n from (select n from rb where rb.h = h.id) d " +
                    "join c on c.n = d.n) l on true",
            ) shouldBe
                "select h.id from holds h join lateral (select d.n from (select n from rb where ${t("rb")} and " +
                "rb.h = h.id) d join c on c.n = d.n where ${t("c")}) l on true where ${t("h")}"
            spliced("select id from a where exists (select 1 from (select a_id from b) x where x.a_id = a.id)") shouldBe
                "select id from a where ${t("a")} and exists (select 1 from (select a_id from b where ${t("b")}) x " +
                "where x.a_id = a.id)"
            spliced("with w as (select id from (select id from a) r) select id from w") shouldBe
                "with w as (select id from (select id from a where ${t("a")}) r) select id from w"
            spliced("with w as (select id from a) select id from (select id from w) r") shouldBe
                "with w as (select id from a where ${t("a")}) select id from (select id from w) r"
            spliced("select id from (with w as (select id from a) select id from w) r") shouldBe
                "select id from (with w as (select id from a where ${t("a")}) select id from w) r"
        }

        test("a set-returning function stays unscoped inside a derived table or after lateral") {
            spliced("select t from (select tag as t from unnest(?) as tag) r") shouldBe
                "select t from (select tag as t from unnest(?) as tag) r"
            spliced("select a.id from a join lateral unnest(a.tags) as tag on true") shouldBe
                "select a.id from a join lateral unnest(a.tags) as tag on true where ${t("a")}"
        }

        test("a hand-written tenant predicate in a derived table is kept, and the splice adds its own") {
            spliced("select id from (select id from b where b.tenant_id = $CALL) r") shouldBe
                "select id from (select id from b where ${t("b")} and b.tenant_id = $CALL) r"
        }

        test("a from item the plugin cannot name, or a right or full join to a subquery, is still refused") {
            refused("select id from (values (1), (2)) v")
            refused("select id from (values (1)) as v(id)")
            refused("select id from (a join b on b.id = a.id)")
            refused("select id from ((select id from a)) r")
            refused("select id from a right join lateral (select id from b) l on true")
            refused("select id from a full join (select id from b) l on l.id = a.id")
            refused("select id from a join lateral b on true")
            refused("select id from a join lateral lateral (select id from b) l on true")
            refused("select id from a where exists (select 1 from (values (1)) v)")
            refused("delete from (select id from a) r")
            refused("update (select id from a) r set n = 1")
            refused("delete from unnest(?) as x")
        }

        test("an escape string ends at its own quote, so nothing after a backslash quote is hidden") {
            listOf(
                """E'\' -- '""", """e'\' /* '""", """E'it\'s'""", """E'\\'""", """E'\\\' -- '""", """E'it''s \' -- '""",
                "E'x'\n  '\\' -- '",
            ).forEach { text ->
                spliced("select $text as t from a") shouldBe "select $text as t from a where ${t("a")}"
                spliced("insert into a (n) select $text from b") shouldBe
                    "insert into a (tenant_id, n) select $CALL, $text from b where ${t("b")}"
                spliced("delete from a where n = $text and id in (select id from b)") shouldBe
                    "delete from a where ${t("a")} and n = $text and id in (select id from b where ${t("b")})"
            }
            spliced("""delete from a where n = E'\' /* ' or m = ?""") shouldBe
                """delete from a where ${t("a")} and ( n = E'\' /* ' or m = ?)"""
            refused("""select E'it\' as t from a""")
        }

        test("a backslash in a plain string, or after a name ending in e, escapes nothing") {
            spliced("""select '\' as t from a""") shouldBe """select '\' as t from a where ${t("a")}"""
            spliced("""select date'\' as t from a""") shouldBe """select date'\' as t from a where ${t("a")}"""
            spliced("""select "e\" as t from a""") shouldBe """select "e\" as t from a where ${t("a")}"""
        }

        test("the values tuple a batch repeats is found once, and anything else is left to a JDBC batch") {
            val tenant = "insert into p (tenant_id, a, b) values ($CALL, ?, ?)"
            valuesTuple(tenant, TENANT) shouldBe tenant.indexOf("($CALL")..tenant.lastIndexOf(')')
            val conflict = "insert into p (a) values (?) on conflict (a) do update set n = excluded.n returning id"
            valuesTuple(conflict, TENANT) shouldBe conflict.indexOf("(?)")..conflict.indexOf("(?)") + 2
            valuesTuple("insert into p (a) values (?), (?)", TENANT) shouldBe null
            valuesTuple("insert into p (a) values ('x')", TENANT) shouldBe null
            valuesTuple("insert into p (a) values (now())", TENANT) shouldBe null
            valuesTuple("insert into p (a) select ?", TENANT) shouldBe null
            valuesTuple("update p set a = ?", TENANT) shouldBe null
        }

        test("a listed untenanted table is never scoped, and the tenant tables beside it still are") {
            val join = "select s.id, u.name from sheets s join users u on u.id = s.user_id"
            spliced("$join where s.day = ?", LISTED) shouldBe "$join where ${t("s")} and s.day = ?"
            spliced("select s.id from sheets s left join public.plans p on p.id = s.plan_id", LISTED) shouldBe
                "select s.id from sheets s left join public.plans p on p.id = s.plan_id where ${t("s")}"
            spliced("select s.id from sheets s, tenants where tenants.id = s.tenant_id", LISTED) shouldBe
                "select s.id from sheets s, tenants where ${t("s")} and tenants.id = s.tenant_id"
            spliced("select id from users where id = ?", LISTED) shouldBe "select id from users where id = ?"
            spliced("select id from USERS", LISTED) shouldBe "select id from USERS"
            spliced("select id from public.plans", LISTED) shouldBe "select id from public.plans"
        }

        test("a listed table inside a lateral, a derived table, exists or a CTE body is not scoped") {
            val lateral = "select s.id, n.name from sheets s join lateral (select u.name from users u " +
                "where u.id = s.user_id) n on true"
            spliced(lateral, LISTED) shouldBe "$lateral where ${t("s")}"
            val derived = "select s.id from sheets s join (select id from tenants) k on k.id = s.tenant_id"
            spliced(derived, LISTED) shouldBe "$derived where ${t("s")}"
            val mixed = "select id from users join b on b.u = users.id"
            spliced("select s.id from sheets s join ($mixed) k on true", LISTED) shouldBe
                "select s.id from sheets s join ($mixed where ${t("b")}) k on true where ${t("s")}"
            val exists = "exists (select 1 from users where users.id = sheets.user_id)"
            spliced("select id from sheets where $exists", LISTED) shouldBe
                "select id from sheets where ${t("sheets")} and $exists"
            val cte = "with x as (select id from users) select s.id from sheets s join x on x.id = s.user_id"
            spliced(cte, LISTED) shouldBe "$cte where ${t("s")}"
        }

        test("a listed table as an update, delete or insert target gets no tenant column") {
            spliced("update users set name = ? where id = ?", LISTED) shouldBe "update users set name = ? where id = ?"
            spliced("update users set n = 1 from sheets s where s.user_id = users.id", LISTED) shouldBe
                "update users set n = 1 from sheets s where ${t("s")} and s.user_id = users.id"
            spliced("delete from public.plans where id in (select plan_id from sheets)", LISTED) shouldBe
                "delete from public.plans where id in (select plan_id from sheets where ${t("sheets")})"
            spliced("insert into users (id, name) values (?, ?)", LISTED) shouldBe
                "insert into users (id, name) values (?, ?)"
            spliced("insert into users (id) select user_id from sheets on conflict do nothing", LISTED) shouldBe
                "insert into users (id) select user_id from sheets where ${t("sheets")} on conflict do nothing"
        }

        test("a table that is not listed is spliced: the list names tables exactly as the statement does") {
            spliced("select id from public.users", LISTED) shouldBe
                "select id from public.users where ${t("public.users")}"
            spliced("select id from plans", LISTED) shouldBe "select id from plans where ${t("plans")}"
            spliced("select id from users_archive", LISTED) shouldBe
                "select id from users_archive where ${t("users_archive")}"
            spliced("insert into plans (id) values (?)", LISTED) shouldBe
                "insert into plans (tenant_id, id) values ($CALL, ?)"
        }

        test("an empty list splices exactly as before") {
            val statements = listOf(
                "select s.id, u.name from sheets s join users u on u.id = s.user_id where s.day = ?",
                "update users set n = 1 from sheets s where s.user_id = users.id",
                "insert into users (id) select user_id from sheets on conflict do nothing",
                "with x as (select id from users) select id from x",
            )
            statements.forEach { sql -> spliced(sql, Tenant("tenant_id", CALL, emptyList())) shouldBe spliced(sql) }
            spliced("select id from users") shouldBe "select id from users where ${t("users")}"
        }

        test("a predicate added at the end of the text goes on a line of its own after a trailing line comment") {
            spliced("select id from a -- c") shouldBe "select id from a -- c\nwhere ${t("a")}"
            spliced("delete from a -- c") shouldBe "delete from a -- c\nwhere ${t("a")}"
            spliced("update a set n = 1 -- c") shouldBe "update a set n = 1 -- c\nwhere ${t("a")}"
            spliced("select id from a union select id from b -- c") shouldBe
                "select id from a where ${t("a")} union select id from b -- c\nwhere ${t("b")}"
            spliced("insert into users (id) select id from a -- c\n on conflict do nothing", LISTED) shouldBe
                "insert into users (id) select id from a -- c\nwhere ${t("a")}\n on conflict do nothing"
            spliced("update a set n = '-- c'") shouldBe "update a set n = '-- c' where ${t("a")}"
        }

        test("a keyword used as a name ends no clause, so a later or is still parenthesised") {
            listOf("t.offset", "t . limit", "t./* c */for", "(t).group", "\u20AClimit", "limit\u20AC", "\u00A0offset")
                .forEach { name ->
                    spliced("delete from a t where $name = 1 or t.id = ?") shouldBe
                        "delete from a t where ${t("t")} and ( $name = 1 or t.id = ?)"
                }
        }

        test("within group ends no clause") {
            spliced("select id from a where rank(1) within group (order by id) > 1 or id = ?") shouldBe
                "select id from a where ${t("a")} and ( rank(1) within group (order by id) > 1 or id = ?)"
        }

        test("an alias runs on through characters past ASCII") {
            spliced("delete from a t\u20AC using b t where t.id = 1") shouldBe
                "delete from a t\u20AC using b t where ${t("t\u20AC")} and ${t("t")} and t.id = 1"
            spliced("delete from a t\uE001 using b t where t.id = 1") shouldBe
                "delete from a t\uE001 using b t where ${t("t\uE001")} and ${t("t")} and t.id = 1"
            spliced("select id from a \u20AC") shouldBe "select id from a \u20AC where ${t("\u20AC")}"
        }

        test("a keyword after a star or a number with a dot is still a keyword") {
            listOf("t.*", "t./* c */*", "1.", "1_000.", "t.a1, 2.").forEach { item ->
                spliced("select $item from a t") shouldBe "select $item from a t where ${t("t")}"
            }
            spliced("select 1.from a") shouldBe "select 1.from a where ${t("a")}"
            spliced("select 1_000.from a") shouldBe "select 1_000.from a where ${t("a")}"
        }

        test("an or after an escape string, or one continued on a later line, is still parenthesised") {
            listOf("E'\\''", "e'\\''", "E'a'\n'\\''", "E'a' -- c\n'\\''", "E'\\\\'", "'a'\n'\\'").forEach { text ->
                spliced("delete from a where b = $text or b <> $text") shouldBe
                    "delete from a where ${t("a")} and ( b = $text or b <> $text" +
                    if ("--" in text) "\n)" else ")"
            }
            refused("select id from a where b = E'a'\n'\\'")
        }

        test("the from of is distinct from is no clause") {
            spliced("select b is distinct from lower(b) as c from a") shouldBe
                "select b is distinct from lower(b) as c from a where ${t("a")}"
            spliced("select b is distinct from (select 3) from a") shouldBe
                "select b is distinct from (select 3) from a where ${t("a")}"
            spliced("update a set f = a.b is distinct from lower(a.b) from c where c.id = a.id") shouldBe
                "update a set f = a.b is distinct from lower(a.b) from c where ${t("a")} and ${t("c")} and c.id = a.id"
            spliced("select distinct 3 from a") shouldBe "select distinct 3 from a where ${t("a")}"
        }

        test("a column labelled distinct or within hides no clause") {
            listOf("id as distinct", "id distinct", "a.distinct", "a.is distinct", "is 'x' distinct").forEach { item ->
                spliced("select $item from a") shouldBe "select $item from a where ${t("a")}"
            }
            spliced("select (select id as distinct from b) from a") shouldBe
                "select (select id as distinct from b where ${t("b")}) from a where ${t("a")}"
            spliced("select id as distinct from a union select id from b") shouldBe
                "select id as distinct from a where ${t("a")} union select id from b where ${t("b")}"
            spliced("select b is not distinct from 3 or b is /* c */ distinct from 4 as c from a") shouldBe
                "select b is not distinct from 3 or b is /* c */ distinct from 4 as c from a where ${t("a")}"
            spliced("select id from a within group by id") shouldBe
                "select id from a within where ${t("within")} group by id"
        }

        test("a name written U&\"...\" is refused, since its escapes can spell any table or column") {
            refused("with u as (select 1 as id) select id from U&\"a\"")
            refused("delete from p using u&\"a\"")
            refused("select id from a where id in (select id from U&\"b\")")
            refused("select t.b from p join a t (U&\"tenant\\005fid\", b) on true")
            spliced("select U&'\\0061' as u, u & \"b\" from a u") shouldBe
                "select U&'\\0061' as u, u & \"b\" from a u where ${t("u")}"
        }

        test("a number ends where its exponent does") {
            listOf("1e3", "1E+3", "1.5e-3", "1.e3", "1.", ".5", "1_000").forEach { number ->
                spliced("select ${number}from a where id = ${number}or true") shouldBe
                    "select ${number}from a where ${t("a")} and ( id = ${number}or true)"
            }
            spliced("select a1.offset from a a1 where a1.limit = 1 or true") shouldBe
                "select a1.offset from a a1 where ${t("a1")} and ( a1.limit = 1 or true)"
        }

        test("a joined function's arguments, a CTE's columns and an untenanted table's rename no tenant column") {
            listOf(
                "join lateral unnest(array[p.tenant_id]) as x(v) on true",
                "cross join lateral generate_series(1, p.tenant_id) g",
                "join lateral unnest(?) as x(tenant_id) on true",
            ).forEach { join -> spliced("select 1 from p $join") shouldBe "select 1 from p $join where ${t("p")}" }
            spliced("select 1 from p join users z (tenant_id) on true", LISTED) shouldBe
                "select 1 from p join users z (tenant_id) on true where ${t("p")}"
            spliced("with c as (select 1) select 1 from p join c z (tenant_id) on true") shouldBe
                "with c as (select 1) select 1 from p join c z (tenant_id) on true where ${t("p")}"
            refused("with c as (select 1) select 1 from p join public.c z (tenant_id) on true")
            refused("select 1 from p where id in (select 1 from b join a z (tenant_id) on true)")
            refused("with c as (select 1 from b join a z (tenant_id) on true) select 1 from c")
        }

        test("an upsert updates only the tenant's own row") {
            val into = "insert into a (tenant_id, id) values ($CALL, ?) on conflict (id)"
            fun upsert(rest: String) = spliced("insert into a (id) values (?) on conflict (id) $rest")
            upsert("do update set n = 1") shouldBe "$into do update set n = 1 where ${t("a")}"
            upsert("do update set n = 1 returning id") shouldBe
                "$into do update set n = 1 where ${t("a")} returning id"
            upsert("do update set n = 1 -- c") shouldBe "$into do update set n = 1 -- c\nwhere ${t("a")}"
            upsert("do update set n = 1 where a.n > 0 or a.n = ? returning id") shouldBe
                "$into do update set n = 1 where ${t("a")} and ( a.n > 0 or a.n = ? ) returning id"
            upsert("where n > 0 or b do update set n = 1") shouldBe
                "$into where n > 0 or b do update set n = 1 where ${t("a")}"
            upsert("do update set n = (select max(n) from b where x = 1)") shouldBe
                "$into do update set n = (select max(n) from b where ${t("b")} and x = 1) where ${t("a")}"
            upsert("do update set n = 1 returning id as where") shouldBe
                "$into do update set n = 1 where ${t("a")} returning id as where"
            upsert("do nothing returning id") shouldBe "$into do nothing returning id"
        }

        test("an upsert names its row by the insert's alias or whole table name, and may read a select") {
            spliced("insert into a as x (id) values (?) on conflict (id) do update set n = 1") shouldBe
                "insert into a as x (tenant_id, id) values ($CALL, ?) on conflict (id) do update set n = 1 " +
                "where ${t("x")}"
            spliced("insert into public.a (id) select id from b on conflict (id) do update set n = 1") shouldBe
                "insert into public.a (tenant_id, id) select $CALL, id from b where ${t("b")} " +
                "on conflict (id) do update set n = 1 where ${t("public.a")}"
            val reads = "select id from c on conflict (id) do update set n = 1"
            spliced("with c as (select 1 as id) insert into c (id) $reads") shouldBe
                "with c as (select 1 as id) insert into c (tenant_id, id) select $CALL, id from c " +
                "on conflict (id) do update set n = 1 where ${t("c")}"
            refused("insert into a (id) values (?) on conflict (id) do select returning id")
            refused("insert into a (id) values (?) on conflict (id) do")
            refused("insert into a as Excluded (id) values (?) on conflict (id) do update set n = 1")
            spliced("insert into users (id) values (?) on conflict (id) do update set n = 1", LISTED) shouldBe
                "insert into users (id) values (?) on conflict (id) do update set n = 1"
        }

        test("an insert's select keeps the space before on conflict") {
            val word = Tenant("tenant_id", "current_setting('t')::int")
            spliced("insert into b (id) select id from a on conflict do nothing", word) shouldBe
                "insert into b (tenant_id, id) select current_setting('t')::int, id from a " +
                "where a.tenant_id = current_setting('t')::int on conflict do nothing"
        }

        test("an insert's tenant value goes after its select's own distinct, and after no other word") {
            fun selects(list: String, valued: String) =
                spliced("insert into b (id) select $list from a") shouldBe
                    "insert into b (tenant_id, id) select $valued from a where ${t("a")}"
            selects("distinct once", "distinct $CALL, once")
            selects("/* c */ distinct id", "/* c */ distinct $CALL, id")
            selects("distinct on (f(')'), b) id", "distinct on (f(')'), b) $CALL, id")
            selects("'x' distinct", "$CALL, 'x' distinct")
        }

        test("a table in parentheses after only is refused") {
            refused("select id from only (a)")
            refused("select b.id from b left join only (a) on true")
            refused("delete from only (a)")
        }

        test("an update or delete target is a table, never the CTE of the same name") {
            spliced("with a as (select 1 as id) delete from a") shouldBe
                "with a as (select 1 as id) delete from a where ${t("a")}"
            spliced("with a as (select 1 as id) update a set n = 1") shouldBe
                "with a as (select 1 as id) update a set n = 1 where ${t("a")}"
        }

        test("a CTE and a table match as Postgres folds their names") {
            spliced("with \"A\" as (select 1 as id) select id from \"a\"") shouldBe
                "with \"A\" as (select 1 as id) select id from \"a\" where ${t("\"a\"")}"
            spliced("with \u00C9 as (select 1 as id) select id from \u00E9") shouldBe
                "with \u00C9 as (select 1 as id) select id from \u00E9 where ${t("\u00E9")}"
            spliced("with A as (select 1 as id) select id from a") shouldBe
                "with A as (select 1 as id) select id from a"
        }

        test("comments end where Postgres ends them") {
            spliced("delete from a /* x /* y */ where id = 1 */") shouldBe
                "delete from a /* x /* y */ where id = 1 */ where ${t("a")}"
            refused("delete from a /* x /* y */ where id = 1")
            spliced("select id from a where id = 1 -- c\r or true\n") shouldBe
                "select id from a where ${t("a")} and ( id = 1 -- c\r or true\n\n)"
        }

        test("a column list on a joined table's alias, which can rename the tenant column, is refused") {
            refused("select t.b from p join a t (tenant_id, b) on true")
            refused("select t.b from p join a as t (tenant_id, b) on true")
            refused("select t.b from p join public.a t (\"tenant_id\", b) on true")
            spliced("select t.b from p join a t (b) on true") shouldBe
                "select t.b from p join a t (b) on true where ${t("p")} and ${t("t")}"
        }

        test("a schema-qualified table is never the CTE of the same name") {
            spliced("with a as (select 1 as id) select id from public.a") shouldBe
                "with a as (select 1 as id) select id from public.a where ${t("public.a")}"
        }

        test("a query inside parentheses that nothing splices is refused") {
            refused("select 3 in ((select id from a) union select id from b)")
            refused("select 3 in ((select id from a) union table b)")
            refused("select 3 in (table b)")
            refused("select id from a where id in (values (1) union select id from b)")
            spliced("select 3 in ((select id from a) union (select id from b))") shouldBe
                "select 3 in ((select id from a where ${t("a")}) union (select id from b where ${t("b")}))"
            spliced("select id as table from a") shouldBe "select id as table from a where ${t("a")}"
        }

        test("an insert's leading with is spliced too") {
            val body = "with x as (select id from a"
            spliced("insert into users (id) $body) select id from x", LISTED) shouldBe
                "insert into users (id) $body where ${t("a")}) select id from x"
            refused("insert into users (id) $body) values ((select max(id) from x))")
            refused("insert into b (id) $body) values ((select max(id) from x))")
            (spliceTenant(LISTED, "insert into users (id) select id from a union values (1)") is Splice.Broken) shouldBe
                true
            spliced("insert into b (id) $body) select id from x on conflict do nothing") shouldBe
                "insert into b (tenant_id, id) $body where ${t("a")}) select $CALL, id from x on conflict do nothing"
        }

        test("union arms are each scoped and keep the space before the set word") {
            spliced("select id from a where x = ? union select id from b") shouldBe
                "select id from a where ${t("a")} and x = ? union select id from b where ${t("b")}"
            spliced("select id from a union all select id from b") shouldBe
                "select id from a where ${t("a")} union all select id from b where ${t("b")}"
        }
    }
}

private const val CALL = "app.current_tenant()"

private val TENANT = Tenant("tenant_id", CALL)

/** users, tenants and public.plans have no tenant column. A bare plans is another table. */
private val LISTED = Tenant("tenant_id", CALL, listOf("users", "tenants", "public.plans"))

private fun t(alias: String): String = "$alias.tenant_id = $CALL"

private fun spliced(sql: String, tenant: Tenant = TENANT): String = when (val result = spliceTenant(tenant, sql)) {
    is Splice.Ready -> result.sql
    is Splice.Broken -> "refused: ${result.message}"
}

private fun refused(sql: String) {
    (spliceTenant(TENANT, sql) is Splice.Broken) shouldBe true
}
