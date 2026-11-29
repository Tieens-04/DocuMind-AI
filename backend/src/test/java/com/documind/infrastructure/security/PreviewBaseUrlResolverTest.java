package com.documind.infrastructure.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.boot.web.server.WebServer;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PreviewBaseUrlResolverTest {

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void resolvesConfiguredPublicBaseUrlAndStripsTrailingSlashes() {
        PreviewBaseUrlResolver resolver = new PreviewBaseUrlResolver(" https://docs.documind.vn/// ", 0);

        assertThat(resolver.resolveBaseUrl()).isEqualTo("https://docs.documind.vn");
        assertThat(resolver.captureCurrentBaseUrl()).isEqualTo("https://docs.documind.vn");
        assertThat(PreviewBaseUrlResolver.fixed("http://localhost:8081/").resolveBaseUrl())
            .isEqualTo("http://localhost:8081");
    }

    @Test
    void resolvesWebServerPortFallbackAndHandlesNullOrInvalidEvents() {
        PreviewBaseUrlResolver resolver = new PreviewBaseUrlResolver("   ", -5);
        assertThat(resolver.resolveBaseUrl()).isEqualTo("http://localhost:8081");

        resolver.onWebServerInitialized(null);
        WebServerInitializedEvent noServerEvent = mock(WebServerInitializedEvent.class);
        when(noServerEvent.getWebServer()).thenReturn(null);
        resolver.onWebServerInitialized(noServerEvent);

        WebServer zeroPortServer = mock(WebServer.class);
        when(zeroPortServer.getPort()).thenReturn(0);
        WebServerInitializedEvent zeroPortEvent = mock(WebServerInitializedEvent.class);
        when(zeroPortEvent.getWebServer()).thenReturn(zeroPortServer);
        resolver.onWebServerInitialized(zeroPortEvent);
        assertThat(resolver.resolveBaseUrl()).isEqualTo("http://localhost:8081");

        WebServer activeServer = mock(WebServer.class);
        when(activeServer.getPort()).thenReturn(19081);
        WebServerInitializedEvent activeEvent = mock(WebServerInitializedEvent.class);
        when(activeEvent.getWebServer()).thenReturn(activeServer);
        resolver.onWebServerInitialized(activeEvent);
        assertThat(resolver.resolveBaseUrl()).isEqualTo("http://localhost:19081");
    }

    @Test
    void managesScopedBaseUrlNestingAndRequestOriginCapture() {
        assertThat(PreviewBaseUrlResolver.captureCurrentRequestOriginOrNull()).isNull();

        PreviewBaseUrlResolver resolver = new PreviewBaseUrlResolver(null, 8081);
        PreviewBaseUrlResolver.runWithBaseUrl("https://outer.documind.vn/", () -> {
            assertThat(resolver.resolveBaseUrl()).isEqualTo("https://outer.documind.vn");
            assertThat(PreviewBaseUrlResolver.captureCurrentRequestOriginOrNull())
                .isEqualTo("https://outer.documind.vn");

            String inner = PreviewBaseUrlResolver.callWithBaseUrl("   ", () -> resolver.resolveBaseUrl());
            assertThat(inner).isEqualTo("https://outer.documind.vn");

            String overridden = PreviewBaseUrlResolver.callWithBaseUrl(
                "https://inner.documind.vn/",
                resolver::resolveBaseUrl
            );
            assertThat(overridden).isEqualTo("https://inner.documind.vn");
            assertThat(resolver.resolveBaseUrl()).isEqualTo("https://outer.documind.vn");
        });
        assertThat(PreviewBaseUrlResolver.captureCurrentRequestOriginOrNull()).isNull();

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/chat");
        req.setScheme("https");
        req.setServerName("proxy.documind.vn");
        req.setServerPort(8443);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
        assertThat(PreviewBaseUrlResolver.captureCurrentRequestOriginOrNull())
            .isEqualTo("https://proxy.documind.vn:8443");
    }
}
