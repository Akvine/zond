package ru.akvine.zond.rules.examples;


import java.util.List;
import java.util.Map;

public final class CassandraContracts {
    private CassandraContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                schema(1185,
                        "(id int, amount int)",
                        "(id int PRIMARY KEY, amount int)"),
                schema(1186,
                        "(id int PRIMARY KEY, ID text)",
                        "(id int PRIMARY KEY, \"ID\" text)"),
                schema(1187,
                        "(id int, kind int, PRIMARY KEY (id,kind,id))",
                        "(id int, kind int, PRIMARY KEY (id,kind))"),
                schema(1188,
                        "(id list<int> PRIMARY KEY, fee int)",
                        "(id frozen<list<int>> PRIMARY KEY, fee int)"),
                schema(1189,
                        "(id int PRIMARY KEY, n int STATIC)",
                        "(id int, kind text, n int STATIC, PRIMARY KEY(id,kind))"),
                schema(1190,
                        "(id int PRIMARY KEY, n counter, x int)",
                        "(id int PRIMARY KEY, n counter, x counter)"),
                schema(1191,
                        "(id int PRIMARY KEY, skills set)",
                        "(id int PRIMARY KEY, skills set<text>)"),
                schema(1192,
                        "(id int PRIMARY KEY, a map<text,set<int>>)",
                        "(id int PRIMARY KEY, a map<text,frozen<set<int>>>)"),
                schema(1193,
                        "(id int PRIMARY KEY, n list<counter>)",
                        "(id int PRIMARY KEY, n list<bigint>)"),
                schema(1194,
                        "(id int,x int,y int,PRIMARY KEY(id,x,y)) WITH CLUSTERING ORDER BY (y DESC)",
                        "(id int,x int,y int,PRIMARY KEY(id,x,y)) WITH CLUSTERING ORDER BY (x ASC,y DESC)"),
                schema(1195,
                        "(id int PRIMARY KEY,n int) WITH default_time_to_live=630720001",
                        "(id int PRIMARY KEY,n int) WITH default_time_to_live=630720000"),
                schema(1196,
                        "(id int PRIMARY KEY,n counter) WITH default_time_to_live=30",
                        "(id int PRIMARY KEY,n counter)"),
                query(1197,
                        "SELECT missing FROM pay",
                        "SELECT paid FROM pay"),
                query(1198,
                        "SELECT * FROM pay WHERE paid=1",
                        "SELECT * FROM pay WHERE client=1"),
                query(1199,
                        "SELECT * FROM pay WHERE client=1 AND seq>0 AND seq>4",
                        "SELECT * FROM pay WHERE client=1 AND seq>0 AND seq<4"),
                query(1200,
                        "SELECT * FROM pay WHERE tags CONTAINS KEY 'x' ALLOW FILTERING",
                        "SELECT * FROM pay WHERE tags CONTAINS 'x' ALLOW FILTERING"),
                query(1201,
                        "SELECT * FROM pay WHERE client='123'",
                        "SELECT * FROM pay WHERE client=123"),
                query(1202,
                        "SELECT 'region' FROM pay",
                        "SELECT region FROM pay"),
                query(1203,
                        "SELECT * FROM pay ORDER BY seq DESC",
                        "SELECT * FROM pay WHERE client=1 ORDER BY seq DESC"),
                query(1204,
                        "SELECT * FROM pay WHERE client=1 ORDER BY seq DESC,region DESC",
                        "SELECT * FROM pay WHERE client=1 ORDER BY seq ASC,region DESC"),
                query(1205,
                        "SELECT * FROM pay PER PARTITION LIMIT 0",
                        "SELECT * FROM pay PER PARTITION LIMIT 10"),
                query(1206,
                        "SELECT DISTINCT client,paid FROM pay",
                        "SELECT DISTINCT client,value FROM pay"),
                query(1207,
                        "SELECT COUNT(*) FROM pay GROUP BY region",
                        "SELECT COUNT(*) FROM pay GROUP BY client"),
                query(1208,
                        "INSERT INTO pay(client,seq) VALUES(1,2)",
                        "INSERT INTO pay(client,seq,region) VALUES(1,2,'A')"),
                query(1209,
                        "INSERT INTO pay(client,seq,region) VALUES(1,2)",
                        "INSERT INTO pay(client,seq,region) VALUES(1,2,'A')"),
                query(1210,
                        "INSERT INTO pay(client,seq,region,seq) VALUES(1,2,'A',3)",
                        "INSERT INTO pay(client,seq,region,paid) VALUES(1,2,'A',3)"),
                query(1211,
                        "UPDATE pay SET tags=['x'] WHERE client=1 AND seq=1 AND region='a'",
                        "UPDATE pay SET tags={'x'} WHERE client=1 AND seq=1 AND region='a'"),
                query(1212,
                        "UPDATE pay SET notes=['x',null] WHERE client=1 AND seq=1 AND region='a'",
                        "UPDATE pay SET notes=['x'] WHERE client=1 AND seq=1 AND region='a'"),
                query(1213,
                        "DELETE FROM pay WHERE client=1 AND paid=0",
                        "DELETE FROM pay WHERE client=1 AND seq=0"),
                query(1214,
                        "UPDATE pay SET value=1 WHERE client=1 AND seq=3",
                        "UPDATE pay SET value=1 WHERE client=1"),
                query(1215,
                        "DELETE client FROM pay WHERE client=1",
                        "DELETE FROM pay WHERE client=1"),
                query(1216,
                        "UPDATE pay SET value=value+1 WHERE client=1",
                        "UPDATE pay SET value=12 WHERE client=1"),
                query(1217,
                        "UPDATE pay USING TIMESTAMP 4 SET value=1 WHERE client=1 IF EXISTS",
                        "UPDATE pay SET value=1 WHERE client=1 IF EXISTS"),
                script(1218,
                        "CREATE TABLE hits(id int PRIMARY KEY, n counter); UPDATE hits SET n=4 WHERE id=1",
                        "CREATE TABLE hits(id int PRIMARY KEY, n counter); UPDATE hits SET n=n+4 WHERE id=1"),
                query(1219,
                        "UPDATE pay SET addresses['a']=1 WHERE client=1 AND seq=2 AND region='x'",
                        "UPDATE pay SET addresses={'a':1} WHERE client=1 AND seq=2 AND region='x'"));
    }

    private static RuleExample schema(int number, String original, String corrected) {
        return script(number, "CREATE TABLE pay " + original, "CREATE TABLE pay " + corrected);
    }

    private static RuleExample query(int number, String original, String corrected) {
        String schema = "CREATE TABLE pay (client int, seq int, region text, paid int, notes list<text>, "
                + "tags set<text>, addresses frozen<map<text,int>>, value int STATIC, "
                + "PRIMARY KEY (client,seq,region)) WITH CLUSTERING ORDER BY (seq DESC,region ASC);\n";
        return script(number, schema + original, schema + corrected);
    }

    private static RuleExample script(int number, String original, String corrected) {
        String path = "src/main/resources/db/ledger.cql";
        return new RuleExample(number, Map.of(path, original + ";"), Map.of(path, corrected + ";"));
    }
}
