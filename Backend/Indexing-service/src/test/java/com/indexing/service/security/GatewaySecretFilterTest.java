package com.indexing.service.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewaySecretFilterTest {

    private final GatewaySecretFilter filter = new GatewaySecretFilter("test-secret");

    @Test
    void rejectsRequestWithoutSecret() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/indexing/repositories");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        // 401 and the chain was never called, so the controller never ran.
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void rejectsWrongSecret() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/indexing/repositories");
        request.addHeader("X-Gateway-Secret", "wrong");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void allowsCorrectSecret() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/indexing/repositories");
        request.addHeader("X-Gateway-Secret", "test-secret");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void healthCheckIsNotFiltered() {
        MockHttpServletRequest health = new MockHttpServletRequest("GET", "/actuator/health");

        assertThat(filter.shouldNotFilter(health)).isTrue();
    }

    @Test
    void refusesToStartWithoutSecret() {
        assertThatThrownBy(() -> new GatewaySecretFilter(" "))
                .isInstanceOf(IllegalStateException.class);
    }
}
