package accuracy;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.scheduling.annotation.Scheduled;

/** Spring регистрирует обе задачи с отложенным первым запуском. */
public class ScheduledFixture {
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @Scheduled(initialDelay = 86_400_000, fixedDelay = 86_400_000)
    public @interface Daily {
    }

    @Daily
    public void cleanup() {
        collect();
    }

    @Scheduled(initialDelay = 86_400_000, fixedRate = 86_400_000)
    public void update() {
        collect();
    }

    public void collect() {
        publish();
    }

    private void publish() {
    }

    public void retired() {
    }
}
