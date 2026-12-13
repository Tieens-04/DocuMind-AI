package com.documind.infrastructure.security;

import com.documind.domain.enums.Role;
import com.documind.exception.InvalidDocumentRequestException;
import com.documind.service.document.CallerContext;
import com.documind.service.document.DevFallbackCallerContextResolver;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.web.servlet.HandlerExceptionResolver;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DevHeaderAuthenticationFilterTest {

    private DevFallbackCallerContextResolver resolver;
    private HandlerExceptionResolver handlerExceptionResolver;
    private DevHeaderAuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        resolver = new DevFallbackCallerContextResolver();
        handlerExceptionResolver = mock(HandlerExceptionResolver.class);
        filter = new DevHeaderAuthenticationFilter(resolver, handlerExceptionResolver);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void enforcesConstructorNullGuardsAndRunsOnAsyncDispatch() {
        assertThatThrownBy(() -> new DevHeaderAuthenticationFilter(null, handlerExceptionResolver))
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("devFallbackCallerContextResolver");
        assertThatThrownBy(() -> new DevHeaderAuthenticationFilter(resolver, null))
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("handlerExceptionResolver");

        assertThat(filter.shouldNotFilterAsyncDispatch()).isFalse();
    }

    @Test
    void populatesPreAuthenticatedSecurityContextFromDevHeadersIncludingBlankAuthAndAsyncDispatch() throws Exception {
        UUID deptId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        UUID userId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/chat/ask");
        request.setDispatcherType(DispatcherType.ASYNC);
        request.setContextPath("/other");
        request.setServletPath("/api/v1/chat/ask");
        request.setRequestURI("/api/v1/chat/ask");
        request.addHeader(HttpHeaders.AUTHORIZATION, "   ");
        request.addHeader(DevFallbackCallerContextResolver.HEADER_DEPARTMENT_ID, deptId.toString());
        request.addHeader(DevFallbackCallerContextResolver.HEADER_USER_ID, userId.toString());
        request.addHeader(DevFallbackCallerContextResolver.HEADER_USER_ROLE, "standard_employee");
        request.setRemoteAddr("10.0.0.15");

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
        verifyNoInteractions(handlerExceptionResolver);

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth).isInstanceOf(PreAuthenticatedAuthenticationToken.class);
        assertThat(auth.getPrincipal()).isEqualTo(new CallerContext(userId, deptId, Role.STANDARD_EMPLOYEE, "10.0.0.15"));
        assertThat(auth.getAuthorities()).extracting("authority").containsExactly("ROLE_STANDARD_EMPLOYEE");

        Object savedAttr = request.getAttribute(RequestAttributeSecurityContextRepository.DEFAULT_REQUEST_ATTR_NAME);
        assertThat(savedAttr).isInstanceOf(SecurityContext.class);
        assertThat(((SecurityContext) savedAttr).getAuthentication()).isSameAs(auth);
    }

    @Test
    void skipsWhenAlreadyAuthenticatedOrNonBlankAuthorizationHeaderPresent() throws Exception {
        DevFallbackCallerContextResolver mockResolver = mock(DevFallbackCallerContextResolver.class);
        DevHeaderAuthenticationFilter filterWithMock = new DevHeaderAuthenticationFilter(mockResolver, handlerExceptionResolver);

        TestingAuthenticationToken existingAuth = new TestingAuthenticationToken("jwt-user", null, "ROLE_SYSTEM_ADMIN");
        existingAuth.setAuthenticated(true);
        SecurityContextHolder.getContext().setAuthentication(existingAuth);

        MockHttpServletRequest preAuthedReq = new MockHttpServletRequest("GET", "/api/v1/documents");
        MockHttpServletResponse preAuthedResp = new MockHttpServletResponse();
        FilterChain chain1 = mock(FilterChain.class);

        filterWithMock.doFilter(preAuthedReq, preAuthedResp, chain1);

        verify(chain1).doFilter(preAuthedReq, preAuthedResp);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(existingAuth);
        verifyNoInteractions(mockResolver);

        SecurityContextHolder.clearContext();

        MockHttpServletRequest bearerReq = new MockHttpServletRequest("GET", "/api/v1/documents");
        bearerReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer some.jwt.token");
        MockHttpServletResponse bearerResp = new MockHttpServletResponse();
        FilterChain chain2 = mock(FilterChain.class);

        filterWithMock.doFilter(bearerReq, bearerResp, chain2);

        verify(chain2).doFilter(bearerReq, bearerResp);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verifyNoInteractions(mockResolver);
    }

    @Test
    void skipsProtectedAuthAdminPreviewContextPathEncodedAndMalformedPercentPaths() throws Exception {
        DevFallbackCallerContextResolver mockResolver = mock(DevFallbackCallerContextResolver.class);
        DevHeaderAuthenticationFilter filterWithMock = new DevHeaderAuthenticationFilter(mockResolver, handlerExceptionResolver);

        for (String protectedPath : new String[]{
            "/api/v1/auth",
            "/api/v1/auth/login",
            "/api/v1/admin",
            "/api/v1/admin/users",
            "/api/v1/documents/" + UUID.randomUUID() + "/content",
            "/api/v1/%61uth/refresh",
            "/api/v1/%61dmin/users",
            "/api/v1/%ZZ/malformed"
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", protectedPath);
            req.setServletPath("");
            req.setRequestURI(protectedPath);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);

            filterWithMock.doFilter(req, resp, chain);

            verify(chain).doFilter(req, resp);
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        }

        // ServletPath hit directly on /api/v1/auth/login
        MockHttpServletRequest servletPathReq = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        servletPathReq.setServletPath("/api/v1/auth/login");
        servletPathReq.setRequestURI("/api/v1/auth/login");
        MockHttpServletResponse servletPathResp = new MockHttpServletResponse();
        FilterChain servletPathChain = mock(FilterChain.class);
        filterWithMock.doFilter(servletPathReq, servletPathResp, servletPathChain);
        verify(servletPathChain).doFilter(servletPathReq, servletPathResp);

        // Context-path stripping hits protected prefix after stripContextPath (including encoded form)
        for (String uriSuffix : new String[]{"/api/v1/auth/refresh", "/api/v1/%61dmin/departments"}) {
            MockHttpServletRequest ctxReq = new MockHttpServletRequest("GET", "/documind" + uriSuffix);
            ctxReq.setContextPath("/documind");
            ctxReq.setServletPath("");
            ctxReq.setRequestURI("/documind" + uriSuffix);
            MockHttpServletResponse ctxResp = new MockHttpServletResponse();
            FilterChain ctxChain = mock(FilterChain.class);

            filterWithMock.doFilter(ctxReq, ctxResp, ctxChain);

            verify(ctxChain).doFilter(ctxReq, ctxResp);
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        }

        // Context-path present with non-protected URI still falls through and resolves
        MockHttpServletRequest allowedCtxReq = new MockHttpServletRequest("GET", "/documind/api/v1/documents");
        allowedCtxReq.setContextPath("/documind");
        allowedCtxReq.setServletPath("");
        allowedCtxReq.setRequestURI("/documind/api/v1/documents");
        when(mockResolver.resolve(allowedCtxReq)).thenReturn(
            new CallerContext(
                DevFallbackCallerContextResolver.DEFAULT_DEV_USER_ID,
                DevFallbackCallerContextResolver.DEFAULT_DEV_DEPARTMENT_ID,
                Role.DEPARTMENT_MANAGER,
                "127.0.0.1"
            )
        );
        MockHttpServletResponse allowedCtxResp = new MockHttpServletResponse();
        FilterChain allowedCtxChain = mock(FilterChain.class);

        filterWithMock.doFilter(allowedCtxReq, allowedCtxResp, allowedCtxChain);

        verify(mockResolver).resolve(allowedCtxReq);
        verify(allowedCtxChain).doFilter(allowedCtxReq, allowedCtxResp);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
    }

    @Test
    void handlesNullRequestUriAndDelegatesInvalidDevHeadersToHandlerExceptionResolver() throws Exception {
        // 1. Null servletPath & null requestURI proceeds safely to resolver
        HttpServletRequest nullUriRequest = mock(HttpServletRequest.class);
        when(nullUriRequest.getDispatcherType()).thenReturn(DispatcherType.REQUEST);
        when(nullUriRequest.getServletPath()).thenReturn(null);
        when(nullUriRequest.getRequestURI()).thenReturn(null);
        when(nullUriRequest.getRemoteAddr()).thenReturn("127.0.0.1");

        MockHttpServletResponse okResp = new MockHttpServletResponse();
        FilterChain okChain = mock(FilterChain.class);

        filter.doFilter(nullUriRequest, okResp, okChain);

        verify(okChain).doFilter(nullUriRequest, okResp);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isInstanceOf(PreAuthenticatedAuthenticationToken.class);

        SecurityContextHolder.clearContext();

        // 2. Invalid header -> clears context and delegates to HandlerExceptionResolver without continuing chain
        MockHttpServletRequest invalidReq = new MockHttpServletRequest("GET", "/api/v1/documents");
        invalidReq.setServletPath("/api/v1/documents");
        invalidReq.setRequestURI("/api/v1/documents");
        invalidReq.addHeader(DevFallbackCallerContextResolver.HEADER_DEPARTMENT_ID, "not-a-uuid");
        MockHttpServletResponse errResp = new MockHttpServletResponse();
        FilterChain blockedChain = mock(FilterChain.class);

        filter.doFilter(invalidReq, errResp, blockedChain);

        verifyNoInteractions(blockedChain);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(handlerExceptionResolver).resolveException(
            eq(invalidReq),
            eq(errResp),
            isNull(),
            any(InvalidDocumentRequestException.class)
        );
    }
}
