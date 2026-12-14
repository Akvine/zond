package accuracy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("dev")
public final class ActiveClient {
    @Value("${sample.channel}")
    private String channel;

    public String channel() {
        return channel;
    }
}
