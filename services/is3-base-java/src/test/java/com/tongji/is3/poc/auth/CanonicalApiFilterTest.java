package com.tongji.is3.poc.auth;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CanonicalApiFilterTest {
    @Test
    void bothPrefixesReachTheSameHandlerAndPreserveTheRequest() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new Handler()).addFilters(new CanonicalApiFilter()).build();
        for (String prefix : new String[]{"/api/v1", "/poc/v1"}) {
            mvc.perform(post(prefix + "/echo").param("value", "参数")
                    .contentType("text/plain;charset=UTF-8").content("内容"))
                .andExpect(status().isOk()).andExpect(content().string("参数：内容"));
        }
        mvc.perform(post("/api/v10/echo").param("value", "参数").content("内容")).andExpect(status().isNotFound());
    }

    @Test
    void cookiesCoverBothPathsWithTheSameLifetimeAndSecureFlags() {
        var cookies = new AccountSessionCookies("production", false);
        var request = new MockHttpServletRequest();
        for (Duration lifetime : new Duration[]{Duration.ofHours(8), Duration.ZERO}) {
            var headers = cookies.headers(request, "opaque", lifetime);
            assertThat(headers).hasSize(2);
            assertThat(Arrays.stream(headers).map(header -> header.replace("/poc/v1", "/api/v1")).distinct().toList())
                .hasSize(1);
            assertThat(headers[0]).contains("Path=/poc/v1", "HttpOnly", "Secure", "SameSite=Lax",
                "Max-Age=" + lifetime.toSeconds());
            assertThat(headers[1]).contains("Path=/api/v1");
        }
    }

    @RestController
    static class Handler {
        @PostMapping(path = "/poc/v1/echo", produces = "text/plain;charset=UTF-8")
        String echo(@RequestParam String value, @RequestBody String body) {
            return value + "：" + body;
        }
    }
}
