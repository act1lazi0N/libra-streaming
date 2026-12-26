package com.libra.streaming.recommendation.engagement.infrastructure;

import com.libra.streaming.recommendation.engagement.application.EngagementProjection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
public class EngagementConfiguration {
    /** One instance serves both ports: the profile lists and their erasure with the profile's tombstone. */
    @Bean
    JdbcEngagementStore engagementStore(JdbcTemplate jdbc) { return new JdbcEngagementStore(jdbc); }

    @Bean
    EngagementProjection engagementProjection(JdbcEngagementStore store) { return new EngagementProjection(store); }
}
