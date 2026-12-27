package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;

public final class SqlRelationalContracts {
    private SqlRelationalContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(827,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        "SELECT plan_id FROM tenants WHERE SUM(fee)>500 GROUP BY plan_id;",
                        "SELECT plan_id FROM tenants GROUP BY plan_id HAVING SUM(fee)>500;"),
                file(828,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        "SELECT id FROM events WHERE RANK() OVER (ORDER BY volume DESC)=1;",
                        "SELECT id FROM (SELECT id,RANK() OVER (ORDER BY volume DESC) n FROM events) r WHERE n=1;"),
                file(829,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        "SELECT COUNT(CASE WHEN volume>0 THEN 1 ELSE 0 END) FROM events;",
                        "SELECT COUNT(CASE WHEN volume>0 THEN 1 END) FROM events;"),
                file(830,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        "SELECT LAST_VALUE(volume) OVER (PARTITION BY owner_id ORDER BY id) FROM events;",
                        "SELECT LAST_VALUE(volume) OVER (PARTITION BY owner_id ORDER BY id ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) FROM events;"),
                file(831,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT t.tenant_id,COUNT(*) FROM tenants t LEFT JOIN events e ON e.owner_id=t.tenant_id GROUP BY t.tenant_id;
                        """,
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT t.tenant_id,COUNT(e.id) FROM tenants t LEFT JOIN events e ON e.owner_id=t.tenant_id GROUP BY t.tenant_id;
                        """),
                file(832,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT t.tenant_id,e.id FROM tenants t LEFT JOIN events e ON e.owner_id=t.tenant_id WHERE e.volume>100;
                        """,
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT t.tenant_id,e.id FROM tenants t LEFT JOIN events e ON e.owner_id=t.tenant_id AND e.volume>100;
                        """),
                file(833,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT t.plan_id,SUM(t.fee) FROM tenants t LEFT JOIN events e ON e.owner_id=t.tenant_id GROUP BY t.plan_id;
                        """,
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT t.plan_id,SUM(t.fee) FROM tenants t GROUP BY t.plan_id;
                        """),
                file(834,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT tenant_id FROM tenants WHERE tenant_id NOT IN (SELECT owner_id FROM events);
                        """,
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT tenant_id FROM tenants WHERE tenant_id NOT IN (SELECT owner_id FROM events WHERE owner_id IS NOT NULL);
                        """),
                file(835,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT t.tenant_id, (SELECT volume FROM events e WHERE e.owner_id=t.tenant_id) FROM tenants t;
                        """,
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT t.tenant_id, (SELECT SUM(volume) FROM events e WHERE e.owner_id=t.tenant_id) FROM tenants t;
                        """),
                file(836,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT DISTINCT ON (owner_id) id FROM events ORDER BY id DESC;
                        """,
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT DISTINCT ON (owner_id) id FROM events ORDER BY owner_id,id DESC;
                        """),
                file(837,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT plan_id,fee,COUNT(*) FROM tenants GROUP BY plan_id;
                        """,
                        """
                        CREATE TABLE tenants (tenant_id int primary key,plan_id int,fee int NOT NULL);
                        CREATE TABLE events (id int primary key,owner_id int REFERENCES tenants(tenant_id),volume int NOT NULL);
                        SELECT plan_id,fee,COUNT(*) FROM tenants GROUP BY plan_id,fee;
                        """),
                file(838,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        "SELECT tenant_id, fee FROM tenants UNION ALL SELECT owner_id FROM events;",
                        "SELECT tenant_id, fee FROM tenants UNION ALL SELECT owner_id,volume FROM events;"),
                file(839,
                        "src/main/resources/db/migration/postgresql/V1__current_plan.sql",
                        "SELECT tenant_id FROM tenants WHERE tenant_id IN (SELECT id,owner_id FROM events);",
                        "SELECT tenant_id FROM tenants WHERE tenant_id IN (SELECT owner_id FROM events);"));
    }
}
