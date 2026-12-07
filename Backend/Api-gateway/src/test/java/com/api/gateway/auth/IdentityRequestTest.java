package com.api.gateway.auth;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

class IdentityRequestTest {

    @Test
    void replacesTheClientsForgedSecretAndUserHeaders() {
        // The browser tries to send its own values for both managed headers.
        MockHttpServletRequest raw = new MockHttpServletRequest();
        raw.addHeader("X-Gateway-Secret", "forged-secret");
        raw.addHeader("X-DevPilot-User", "someone-else");

        SessionIdentityFilter.IdentityRequest wrapped =
                new SessionIdentityFilter.IdentityRequest(raw, "alice", "real-secret");

        // Our values win, and each managed header appears exactly once.
        assertThat(wrapped.getHeader("X-Gateway-Secret")).isEqualTo("real-secret");
        assertThat(wrapped.getHeader("X-DevPilot-User")).isEqualTo("alice");
        assertThat(Collections.list(wrapped.getHeaderNames()))
                .filteredOn(n -> n.equalsIgnoreCase("X-Gateway-Secret")).hasSize(1);
        assertThat(Collections.list(wrapped.getHeaderNames()))
                .filteredOn(n -> n.equalsIgnoreCase("X-DevPilot-User")).hasSize(1);
    }

    @Test
    void publicRequestHasSecretButNoUserHeader() {
        MockHttpServletRequest raw = new MockHttpServletRequest();
        raw.addHeader("X-DevPilot-User", "forged");

        SessionIdentityFilter.IdentityRequest wrapped =
                new SessionIdentityFilter.IdentityRequest(raw, null, "real-secret");

        assertThat(wrapped.getHeader("X-Gateway-Secret")).isEqualTo("real-secret");
        assertThat(wrapped.getHeader("X-DevPilot-User")).isNull();
    }
}
