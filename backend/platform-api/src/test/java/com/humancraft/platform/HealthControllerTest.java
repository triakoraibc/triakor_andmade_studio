package com.humancraft.platform;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.TestPropertySource;

@WebMvcTest(HealthController.class)
@Import(SecurityConfiguration.class)
@TestPropertySource(properties = {
    "security.jwt.issuer=https://auth.test",
    "security.jwt.audience=humancraft-platform-api",
    "security.jwt.hmac-secret=test-jwt-signing-secret-value-at-least-32",
    "object-storage.signing-secret=test-object-storage-signing-secret-at-least-32"
})
class HealthControllerTest {
    @Autowired
    private MockMvc mockMvc;

    @Test
    void healthEndpointReturnsUp() throws Exception {
        mockMvc.perform(get("/api/v1/health"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("UP"))
            .andExpect(jsonPath("$.service").value("human-craft-platform-api"));
    }
}

