package net.cumba.corej.editor.config;

import java.time.InstantSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The clock the time-keyed rules read (how long a session's read authorisation is believed, how
 * long a forge outage is bridged): a bean, so a test moves time by hand instead of waiting.
 */
@Configuration
public class TimeConfig
{

    /** The system clock. */
    @Bean
    InstantSource editorClock()
    {
        return InstantSource.system();
    }
}
