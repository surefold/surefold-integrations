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
            refused("select E'it\\'s' as t from a")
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
