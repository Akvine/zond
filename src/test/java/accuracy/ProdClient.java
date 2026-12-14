package accuracy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("prod")
public final class ProdClient {
    @Value("${sample.channel}")
    private String channel;

    public String channel() {
        return channel;
    }
}
