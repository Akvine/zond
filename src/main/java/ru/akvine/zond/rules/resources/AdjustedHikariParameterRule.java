package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.binding.HikariPools;
import ru.akvine.zond.rules.support.binding.HikariPools.Pool;
import ru.akvine.zond.rules.support.binding.HikariPools.Setting;

@Component
public class AdjustedHikariParameterRule extends EnterpriseRule {
    public AdjustedHikariParameterRule() {
        super(RuleCodes.ADJUSTED_HIKARI_PARAMETER_RULE_CODE,
                "При проверке пула HikariCP заменит или отключит настройку",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        for (Pool pool : HikariPools.of(scan)) {
            long lifetime = pool.get("maxLifetime").map(Setting::value).orElse(0L);
            if (lifetime > 0 && lifetime < 30000) {
                pool.get("maxLifetime").filter(Setting::explicit).ifPresent(value ->
                        value.report(scan, "Срок меньше 30 секунд заменяется стандартным значением"));
                lifetime = 0;
            }
            inspectLifetime(scan, pool, lifetime);
            inspectSize(scan, pool, lifetime);
        }
    }

    private void inspectLifetime(Review scan, Pool pool, long lifetime) {
        Setting keepalive = pool.get("keepaliveTime").orElse(null);
        if (keepalive != null && keepalive.value() != 0) {
            if (keepalive.value() < 30000) {
                pool.report(scan, keepalive, "При интервале меньше 30 секунд keepalive отключается");
            } else if (lifetime > 0 && keepalive.value() >= lifetime) {
                pool.report(scan, keepalive, "Для keepalive нужен интервал строго меньше maxLifetime", "maxLifetime");
            }
        }
        Setting leak = pool.get("leakDetectionThreshold").orElse(null);
        if (leak != null && leak.value() > 0) {
            if (leak.value() < 2000) {
                pool.report(scan, leak, "При пороге меньше двух секунд поиск утечек отключается");
            } else if (lifetime > 0 && leak.value() > lifetime) {
                pool.report(scan, leak, "Порог поиска утечек превышает maxLifetime", "maxLifetime");
            }
        }
    }

    private void inspectSize(Review scan, Pool pool, long lifetime) {
        Setting minimum = pool.get("minimumIdle").orElse(null);
        long maximum = pool.get("maximumPoolSize").map(Setting::value).orElse(-1L);
        if (minimum == null || maximum < 1 || minimum.value() < 0) {
            return;
        }
        if (minimum.value() > maximum) {
            pool.report(scan, minimum, "minimumIdle уменьшается до maximumPoolSize", "maximumPoolSize");
            return;
        }
        Setting idle = pool.get("idleTimeout").orElse(null);
        if (idle == null || idle.value() <= 0 || minimum.value() == maximum) {
            return;
        }
        if (lifetime > 0 && idle.value() > lifetime - 1000) {
            pool.report(scan, idle, "Между idleTimeout и maxLifetime должен остаться запас не менее секунды",
                    "maxLifetime", "minimumIdle", "maximumPoolSize");
        } else if (idle.value() < 10000) {
            pool.report(scan, idle, "Срок простоя меньше 10 секунд заменяется стандартным значением",
                    "minimumIdle", "maximumPoolSize");
        }
    }
}
