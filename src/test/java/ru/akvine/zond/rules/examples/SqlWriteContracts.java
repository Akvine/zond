package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;

public final class SqlWriteContracts {
    private SqlWriteContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(840,
                        "src/main/resources/db/migration/postgresql/V1__payments.sql",
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        SELECT DISTINCT region FROM wallets FOR UPDATE;
                        """,
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        SELECT region FROM wallets FOR UPDATE;
                        """),
                file(841,
                        "src/main/resources/db/migration/postgresql/V1__payments.sql",
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        INSERT INTO wallets(id,region,amount) VALUES (10,1,7) ON CONFLICT (region) DO UPDATE SET amount=excluded.amount;
                        """,
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        INSERT INTO wallets(id,region,amount) VALUES (10,1,7) ON CONFLICT (id) DO UPDATE SET amount=excluded.amount;
                        """),
                file(842,
                        "src/main/resources/db/migration/postgresql/V1__payments.sql",
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        INSERT INTO wallets(id,region,amount) VALUES (1,1,9),(1,3,7) ON CONFLICT(id) DO UPDATE SET amount=excluded.amount;
                        """,
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        INSERT INTO wallets(id,region,amount) VALUES (1,1,9),(2,3,7) ON CONFLICT(id) DO UPDATE SET amount=excluded.amount;
                        """),
                file(843,
                        "src/main/resources/db/migration/postgresql/V1__payments.sql",
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        UPDATE wallets w SET amount=d.value_int FROM deposits d WHERE d.wallet_id=w.id;
                        """,
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        UPDATE wallets w SET amount=d.net FROM (SELECT wallet_id, SUM(value_int) net FROM deposits GROUP BY wallet_id) d WHERE d.wallet_id=w.id;
                        """),
                file(844,
                        "src/main/resources/db/migration/postgresql/V1__payments.sql",
                        """
                        CREATE TABLE groups_table (id int PRIMARY KEY, parent int REFERENCES groups_table(id));
                        WITH RECURSIVE tree(id,parent,layer) AS (
                          SELECT id,parent,0 FROM groups_table WHERE id=2
                          UNION ALL
                          SELECT g.id,g.parent,t.layer+1 FROM tree t JOIN groups_table g ON g.parent=t.id
                        ) SELECT id FROM tree;
                        """,
                        """
                        CREATE TABLE groups_table (id int PRIMARY KEY, parent int REFERENCES groups_table(id));
                        WITH RECURSIVE tree(id,parent,layer) AS (
                          SELECT id,parent,0 FROM groups_table WHERE id=2
                          UNION ALL
                          SELECT g.id,g.parent,t.layer+1 FROM tree t JOIN groups_table g ON g.parent=t.id WHERE t.layer<20
                        ) SELECT id FROM tree;
                        """),
                file(845,
                        "src/main/resources/db/migration/postgresql/V1__payments.sql",
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        BEGIN;
                        CREATE INDEX CONCURRENTLY ix_region ON wallets(region);
                        COMMIT;
                        """,
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        CREATE INDEX CONCURRENTLY ix_region ON wallets(region);
                        """),
                file(846,
                        "src/main/resources/db/migration/postgresql/V1__payments.sql",
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        UPDATE wallets w SET w.amount=w.amount+1 WHERE w.id=2;
                        """,
                        """
                        CREATE TABLE wallets (id int PRIMARY KEY, region int, amount int);
                        CREATE TABLE deposits (id int PRIMARY KEY, wallet_id int REFERENCES wallets(id), value_int int);
                        UPDATE wallets w SET amount=w.amount+1 WHERE w.id=2;
                        """));
    }
}
