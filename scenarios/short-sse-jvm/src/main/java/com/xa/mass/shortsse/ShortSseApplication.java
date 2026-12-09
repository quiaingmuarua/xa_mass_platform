package com.xa.mass.shortsse;

import com.xa.mass.server.XaMassServerConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Import;

/** Explicit source-only assembly. Production Boot never imports the experiment. */
@SpringBootConfiguration
@EnableAutoConfiguration
@Import({XaMassServerConfiguration.class, ShortSseConfiguration.class})
public class ShortSseApplication {
    public static void main(String[] args) {
        SpringApplication.run(ShortSseApplication.class, args);
    }
}
