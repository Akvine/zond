package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Sink;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Выбирает только команды коллекции от db, не произвольные одноимённые вызовы JavaScript. */
public final class MongoScript {
    private final MongoScriptTokens tokens;
    private final TextFile file;
    private final MongoChecks checks;

    private MongoScript(TextFile file, MongoChecks checks) {
        this.tokens = MongoScriptTokens.parse(file.lines());
        this.file = file;
        this.checks = checks;
    }

    public static void inspect(TextFile file, MongoChecks checks) {
        MongoScript script = new MongoScript(file, checks);
        script.commands();
    }

    private void commands() {
        for (int i = 0; i < tokens.count(); i++) {
            if (!tokens.name(i).equals("db") || tokens.name(i - 1).equals(".")) {
                continue;
            }
            int next = collection(i + 1);
            if (next < 0 || !tokens.name(next).equals(".") || !tokens.name(next + 2).equals("(")
                    || tokens.end(next + 2) <= next + 2) {
                continue;
            }
            String name = tokens.name(next + 1);
            List<YamlNode> args = tokens.arguments(next + 2);
            Sink sink = checks.at(file.path(), tokens.line(next + 1));
            if (name.equals("ensureIndex")) {
                name = "createIndex";
            } else if (name.equals("update")) {
                YamlNode update = MongoFields.at(args, 1);
                name = update.isMap() && update.entries().keySet().stream().noneMatch(key -> key.startsWith("$"))
                        ? "replaceOne" : "updateOne";
            } else if (name.equals("remove") || name.equals("count")) {
                name = "deleteMany";
            }
            if (!MongoOperations.supported(name)) {
                continue;
            }
            MongoOperations.collection(name, args, sink);
            if (name.equals("find") || name.equals("findOne")) {
                YamlNode filter = MongoFields.at(args, 0);
                MongoProjection.project(MongoFields.at(args, 1), false,
                        args.isEmpty() || filter.isMap() && filter.entries().isEmpty(), sink);
            }
            i = tokens.end(next + 2);
            if (name.equals("find")) {
                cursor(i + 1, args.isEmpty() ? YamlNode.map(1, Map.of()) : args.get(0));
            }
        }
    }

    private int collection(int index) {
        int start = index;
        if (tokens.name(start).equals(".") && tokens.name(start + 1).equals("getSiblingDB")
                && tokens.name(start + 2).equals("(")) {
            start = tokens.end(start + 2) + 1;
        }
        if (tokens.name(start).equals("[")) {
            return tokens.end(start) + 1;
        }
        if (!tokens.name(start).equals(".") || tokens.name(start + 1).isEmpty()) {
            return -1;
        }
        if (tokens.name(start + 1).equals("getCollection") && tokens.name(start + 2).equals("(")) {
            return tokens.end(start + 2) + 1;
        }
        return start + 2;
    }

    private void cursor(int start, YamlNode query) {
        int index = start;
        Map<String, Integer> last = new LinkedHashMap<>();
        boolean materialized = false;
        YamlNode hint = YamlNode.missing();
        boolean ordinary = true;
        while (tokens.name(index).equals(".") && tokens.name(index + 2).equals("(")
                && tokens.end(index + 2) > index + 2) {
            String method = tokens.name(index + 1);
            if (method.equals("toArray")) {
                materialized = true;
                break;
            }
            if (method.equals("limit") || method.equals("sort")) {
                last.put(method, index + 1);
            } else if (method.equals("hint")) {
                hint = MongoFields.at(tokens.arguments(index + 2), 0);
            } else if (method.equals("collation") || method.equals("explain")) {
                ordinary = false;
            } else if (!method.equals("skip") && !method.equals("batchSize") && !method.equals("pretty")) {
                break;
            }
            index = tokens.end(index + 2) + 1;
        }
        for (Map.Entry<String, Integer> entry : last.entrySet()) {
            int method = entry.getValue();
            YamlNode arg = MongoFields.at(tokens.arguments(method + 1), 0);
            Sink sink = checks.at(file.path(), tokens.line(method));
            MongoOperations.cursor(entry.getKey(), arg, materialized, sink);
            if (ordinary && entry.getKey().equals("sort")) {
                MongoSortPlan.check(query, arg, hint, sink);
            }
        }
    }
}
