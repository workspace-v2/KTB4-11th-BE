package com.stock_spoon.river_be.config;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "kakao.client-id=lab", "kakao.redirect-uri=http://localhost/callback",
        "kakao.frontend-origin=http://localhost", "management.endpoint.health.probes.enabled=true",
        "management.endpoint.health.group.liveness.include=livenessState",
        "management.endpoint.health.group.readiness.include=readinessState,db,redis",
        "management.endpoint.health.show-details=never"})
@Import(RuntimeProbeTests.ProbeDependencies.class)
class RuntimeProbeTests {
    static final AtomicBoolean REDIS_UP = new AtomicBoolean(true);
    @Autowired WebApplicationContext context;
    MockMvc mvc;

    @TestConfiguration(proxyBeanMethods = false)
    static class ProbeDependencies {
        @Bean(name = "redisHealthContributor")
        HealthIndicator redisHealth() {
            return () -> REDIS_UP.get() ? Health.up().build() : Health.down().build();
        }
    }

    @BeforeEach
    void prepare() {
        REDIS_UP.set(true);
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void exactProbePathsArePublicAndBusinessRoutesRemainProtected() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk())
                .andExpect(jsonPath("$.components").doesNotExist());
        mvc.perform(get("/api/v1/users/me/accounts")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health/unlisted")).andExpect(status().isUnauthorized());
    }

    @Test
    void redisFailureOnlyChangesReadinessAndRecoveryRestoresIt() throws Exception {
        try {
            REDIS_UP.set(false);
            mvc.perform(get("/actuator/health/readiness")).andExpect(status().isServiceUnavailable());
            mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
            REDIS_UP.set(true);
            mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
        } finally {
            REDIS_UP.set(true);
        }
    }
}
