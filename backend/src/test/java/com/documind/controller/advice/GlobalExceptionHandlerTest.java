package com.documind.controller.advice;

import com.documind.exception.AccountDisabledException;
import com.documind.exception.AdminConflictException;
import com.documind.exception.AuthStateStoreUnavailableException;
import com.documind.exception.AuthenticationRequiredException;
import com.documind.exception.DocumentAccessDeniedException;
import com.documind.exception.DocumentNotFoundException;
import com.documind.exception.DocumentStorageException;
import com.documind.exception.DocumentTooLargeException;
import com.documind.exception.DuplicateDocumentException;
import com.documind.exception.InvalidAdminRequestException;
import com.documind.exception.InvalidChatRequestException;
import com.documind.exception.InvalidCredentialsException;
import com.documind.exception.InvalidDocumentRequestException;
import com.documind.exception.InvalidTokenException;
import com.documind.exception.LlmProviderException;
import com.documind.exception.RateLimitExceededException;
import com.documind.exception.RateLimitStoreUnavailableException;
import com.documind.exception.UnsupportedDocumentTypeException;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.lang.reflect.Method;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @SuppressWarnings("unused")
    private void dummyMethod(String param) {
    }

    @Test
    void mapsAllDomainAndValidationAndFrameworkExceptionsToProblemDetails() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/documents");
        MockHttpServletRequest invalidUriReq = new MockHttpServletRequest("GET", "/bad uri with spaces");

        assertThat(handler.handleInvalidRequest(new InvalidDocumentRequestException("bad"), req).getStatusCode())
            .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(handler.handleMissingRequestPart(new MissingServletRequestPartException("file"), req).getStatusCode())
            .isEqualTo(HttpStatus.BAD_REQUEST);

        Method dummy = GlobalExceptionHandlerTest.class.getDeclaredMethod("dummyMethod", String.class);
        MethodParameter mp = new MethodParameter(dummy, 0);
        assertThat(handler.handleTypeMismatch(
            new MethodArgumentTypeMismatchException("abc", UUID.class, "id", mp, new IllegalArgumentException()), req
        ).getBody().getDetail()).contains("UUID");
        assertThat(handler.handleTypeMismatch(
            new MethodArgumentTypeMismatchException("abc", null, "id", mp, new IllegalArgumentException()), invalidUriReq
        ).getBody().getInstance()).isNull();

        assertThat(handler.handleMultipartException(new MultipartException("corrupt"), req).getStatusCode())
            .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(handler.handleMultipartException(new MaxUploadSizeExceededException(100L), req).getStatusCode())
            .isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(handler.handleMaxUploadSizeExceeded(new MaxUploadSizeExceededException(100L), req).getStatusCode())
            .isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);

        ResponseEntity<ProblemDetail> authReq = handler.handleAuthenticationRequired(
            new AuthenticationRequiredException("login needed"), req);
        assertThat(authReq.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(authReq.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).contains("Bearer");

        ResponseEntity<ProblemDetail> badCreds = handler.handleInvalidCredentials(new InvalidCredentialsException("bad creds"), req);
        assertThat(badCreds.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(badCreds.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).contains("Bearer");

        ResponseEntity<ProblemDetail> expiredTokenResp = handler.handleInvalidToken(
            new InvalidTokenException(InvalidTokenException.CODE_TOKEN_EXPIRED, "expired"), req);
        assertThat(expiredTokenResp.getBody().getTitle()).isEqualTo("Token Expired");
        assertThat(expiredTokenResp.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE))
            .contains("Bearer")
            .contains("invalid_token");
        ResponseEntity<ProblemDetail> revokedTokenResp = handler.handleInvalidToken(
            new InvalidTokenException(InvalidTokenException.CODE_TOKEN_REVOKED, "revoked"), req);
        assertThat(revokedTokenResp.getBody().getTitle()).isEqualTo("Token Revoked");
        assertThat(revokedTokenResp.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE))
            .contains("Bearer")
            .contains("invalid_token");
        ResponseEntity<ProblemDetail> reusedTokenResp = handler.handleInvalidToken(
            new InvalidTokenException(InvalidTokenException.CODE_REFRESH_TOKEN_REUSED, "reused"), req);
        assertThat(reusedTokenResp.getBody().getTitle()).isEqualTo("Refresh Token Reused");
        assertThat(reusedTokenResp.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE))
            .contains("Bearer")
            .contains("invalid_token");
        ResponseEntity<ProblemDetail> otherTokenResp = handler.handleInvalidToken(
            new InvalidTokenException("OTHER", "invalid"), req);
        assertThat(otherTokenResp.getBody().getTitle()).isEqualTo("Invalid Token");
        assertThat(otherTokenResp.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE))
            .contains("Bearer")
            .contains("invalid_token");

        assertThat(handler.handleAccountDisabled(new AccountDisabledException("disabled"), req).getStatusCode())
            .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(handler.handleAuthStateStoreUnavailable(new AuthStateStoreUnavailableException("down"), null).getStatusCode())
            .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        ResponseEntity<ProblemDetail> rateLimited = handler.handleRateLimitExceeded(
            new RateLimitExceededException(12L, "slow down"), req);
        assertThat(rateLimited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(rateLimited.getHeaders().getContentType()).isEqualTo(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(rateLimited.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("12");
        ResponseEntity<ProblemDetail> rateLimitUnavailable = handler.handleRateLimitStoreUnavailable(
            new RateLimitStoreUnavailableException("down"), null);
        assertThat(rateLimitUnavailable.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(rateLimitUnavailable.getHeaders().getContentType()).isEqualTo(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON);

        assertThat(handler.handleSpringAccessDenied(new AccessDeniedException("no"), req).getStatusCode())
            .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(handler.handleAccessDenied(new DocumentAccessDeniedException("no"), req).getStatusCode())
            .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(handler.handleNotFound(new DocumentNotFoundException(UUID.randomUUID()), req).getStatusCode())
            .isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<ProblemDetail> dupWithNulls = handler.handleDuplicateDocument(
            new DuplicateDocumentException(null, null, "dup"), req);
        assertThat(dupWithNulls.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        ResponseEntity<ProblemDetail> dupWithFields = handler.handleDuplicateDocument(
            new DuplicateDocumentException(UUID.randomUUID(), "abc", "dup"), req);
        assertThat(dupWithFields.getBody().getProperties()).containsKeys("existingDocumentId", "fileHash");

        assertThat(handler.handleDocumentTooLarge(new DocumentTooLargeException(10L, "big"), req).getStatusCode())
            .isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(handler.handleUnsupportedType(new UnsupportedDocumentTypeException("  ", "bad mime"), req)
            .getBody().getProperties()).containsEntry("detectedMimeType", "application/octet-stream");
        assertThat(handler.handleUnsupportedType(new UnsupportedDocumentTypeException("application/zip", "bad mime"), req)
            .getBody().getProperties()).containsEntry("detectedMimeType", "application/zip");

        assertThat(handler.handleInvalidChatRequest(new InvalidChatRequestException("bad"), req).getStatusCode())
            .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(handler.handleInvalidAdminRequest(new InvalidAdminRequestException("bad"), req).getStatusCode())
            .isEqualTo(HttpStatus.BAD_REQUEST);

        java.util.Map<String, String> expectedConflictTitles = java.util.Map.of(
            AdminConflictException.CODE_DUPLICATE_DEPARTMENT_CODE, "Duplicate Department Code",
            AdminConflictException.CODE_DEPARTMENT_IN_USE, "Department In Use",
            AdminConflictException.CODE_DUPLICATE_EMAIL, "Duplicate User Email",
            AdminConflictException.CODE_ADMIN_SELF_MODIFICATION_FORBIDDEN, "Admin Self Modification Forbidden",
            AdminConflictException.CODE_LAST_ACTIVE_ADMIN, "Last Active Admin Protected",
            "OTHER_CONFLICT", "Administrative Conflict"
        );
        for (var entry : expectedConflictTitles.entrySet()) {
            ResponseEntity<ProblemDetail> conflictResp = handler.handleAdminConflict(
                new AdminConflictException(entry.getKey(), "msg"), req);
            assertThat(conflictResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(conflictResp.getBody().getTitle()).isEqualTo(entry.getValue());
            assertThat(conflictResp.getBody().getProperties()).containsEntry("errorCode", entry.getKey());
        }

        BeanPropertyBindingResult binding = new BeanPropertyBindingResult(new Object(), "req");
        binding.addError(new FieldError("req", "email", "must not be blank"));
        assertThat(handler.handleMethodArgumentNotValid(new MethodArgumentNotValidException(mp, binding), req)
            .getBody().getDetail()).isEqualTo("must not be blank");
        BeanPropertyBindingResult emptyBinding = new BeanPropertyBindingResult(new Object(), "req");
        assertThat(handler.handleMethodArgumentNotValid(new MethodArgumentNotValidException(mp, emptyBinding), req)
            .getBody().getDetail()).isEqualTo("Request validation failed");

        assertThat(handler.handleMessageNotReadable(
            new HttpMessageNotReadableException("bad", mock(HttpInputMessage.class)), req).getStatusCode())
            .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(handler.handleStorageUnavailable(new DocumentStorageException("s3 down", new RuntimeException("io")), null).getStatusCode())
            .isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(handler.handleLlmProviderUnavailable(new LlmProviderException("llm down"), null).getStatusCode())
            .isEqualTo(HttpStatus.BAD_GATEWAY);

        assertThat(handler.handleAsyncRequestNotUsable(new AsyncRequestNotUsableException("closed"), null)).isNull();
        assertThat(handler.handleAsyncRequestTimeout(new AsyncRequestTimeoutException(), null)).isNull();

        MockHttpServletResponse committedResp = new MockHttpServletResponse();
        committedResp.setCommitted(true);
        assertThat(handler.handleUnhandledException(new RuntimeException("boom"), req, committedResp)).isNull();

        ResponseEntity<ProblemDetail> clientErr = handler.handleUnhandledException(
            new ErrorResponseException(HttpStatus.METHOD_NOT_ALLOWED), req);
        assertThat(clientErr.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        ResponseEntity<ProblemDetail> serverErr = handler.handleUnhandledException(
            new ErrorResponseException(HttpStatus.INTERNAL_SERVER_ERROR), null);
        assertThat(serverErr.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(serverErr.getBody().getDetail()).isEqualTo("An unexpected internal error occurred");
        assertThat(serverErr.getBody().getProperties()).containsEntry("errorCode", "INTERNAL_ERROR");

        ResponseEntity<ProblemDetail> genericErr = handler.handleUnhandledException(
            new RuntimeException("secret sql detail"), null);
        assertThat(genericErr.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(genericErr.getBody().getTitle()).isEqualTo("Internal Server Error");
        assertThat(genericErr.getBody().getDetail()).isEqualTo("An unexpected internal error occurred");
        assertThat(genericErr.getBody().getDetail()).doesNotContain("secret sql detail");
        assertThat(genericErr.getBody().getProperties()).containsEntry("errorCode", "INTERNAL_ERROR");
    }
}
