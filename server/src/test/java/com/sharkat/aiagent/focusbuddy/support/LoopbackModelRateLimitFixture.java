package com.sharkat.aiagent.focusbuddy.support;

import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Duration;

/** Only for regressions using a loopback fake provider outside global-limit acceptance. */
@TestConfiguration(proxyBeanMethods = false)
public class LoopbackModelRateLimitFixture {
    @Bean
    @Primary
    public GlobalModelRateLimiter loopbackModelRateLimiter() { return allow(); }

    public static GlobalModelRateLimiter allow() {
        return attempt -> new GlobalModelRateLimiter.Permit(System.nanoTime() + Duration.ofSeconds(30).toNanos(),
                false, () -> true, state -> { });
    }
}
