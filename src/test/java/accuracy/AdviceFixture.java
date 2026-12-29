package accuracy;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdviceFixture {
    public boolean injected;
    public boolean observed;
    public boolean dormant;

    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @Scheduled(initialDelay = 86_400_000, fixedDelay = 86_400_000)
    public @interface Nightly {
    }

    @Autowired
    public void wire(ApplicationContext context) {
        injected = context != null;
    }

    @Transactional
    @EventListener(ContextRefreshedEvent.class)
    public void onRefresh() {
        Runnable action = this::record;
        action.run();
    }

    @Async
    private void record() {
        observed = true;
    }

    @Transactional
    @Nightly
    public void update() {
    }

    @Async
    public void retired() {
        dormant = true;
    }

    @Transactional
    private void legacy() {
        dormant = true;
    }
}
