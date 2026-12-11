package club.pigeon.api;

import club.pigeon.ingest.EventParser;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AppConfig {
    @Bean
    EventParser eventParser() {
        return new EventParser();
    }
}
