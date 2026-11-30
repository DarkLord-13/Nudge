package com.example.nudge;

import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationInitializer;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Nudge backend entry point; deployment mode controls API-side scheduling and worker listeners. */
@SpringBootApplication
@EnableScheduling
public class NudgeApplication {

    public static void main(String[] args) {
        if (args.length > 0 && "migrate".equals(args[0])) {
            migrate(Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        SpringApplication.run(NudgeApplication.class, args);
    }

    /** Runs embedded Flyway migrations without starting the web server, broker, or scheduled jobs. */
    private static void migrate(String[] args) {
        try (var context = new SpringApplicationBuilder(MigrationConfiguration.class)
                .web(WebApplicationType.NONE).run(args)) {
            // Fail rather than report success if Flyway was disabled by external configuration.
            context.getBean(FlywayMigrationInitializer.class);
        }
    }

    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
    static class MigrationConfiguration {
    }
}
