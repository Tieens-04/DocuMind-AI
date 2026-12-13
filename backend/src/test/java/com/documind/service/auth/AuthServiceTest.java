package com.documind.service.auth;

import com.documind.controller.dto.auth.AuthTokenResponse;
import com.documind.controller.dto.auth.LoginRequest;
import com.documind.controller.dto.auth.LogoutRequest;
import com.documind.controller.dto.auth.RefreshTokenRequest;
import com.documind.controller.dto.auth.UserProfileResponse;
import com.documind.domain.entity.AuditLogEntity;
import com.documind.domain.entity.DepartmentEntity;
import com.documind.domain.entity.RefreshTokenEntity;
import com.documind.domain.entity.UserEntity;
import com.documind.domain.enums.AuditActionType;
import com.documind.domain.enums.Role;
import com.documind.exception.AccountDisabledException;
import com.documind.exception.InvalidCredentialsException;
import com.documind.exception.InvalidTokenException;
import com.documind.exception.RateLimitExceededException;
import com.documind.infrastructure.ratelimit.RateLimitService;
import com.documind.infrastructure.security.CustomUserDetails;
import com.documind.infrastructure.security.JwtProperties;
import com.documind.infrastructure.security.JwtService;
import com.documind.repository.AuditLogRepository;
import com.documind.repository.RefreshTokenRepository;
import com.documind.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-11-19T10:00:00Z");
    private static final UUID HR_DEPT_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID USER_ID = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private static final UUID OTHER_USER_ID = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");

    private UserRepository userRepository;
    private RefreshTokenRepository refreshTokenRepository;
    private AuditLogRepository auditLogRepository;
    private RecordingTransactionManager transactionManager;
    private PasswordEncoder passwordEncoder;
    private JwtService jwtService;
    private TokenBlacklistService tokenBlacklistService;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        refreshTokenRepository = mock(RefreshTokenRepository.class);
        auditLogRepository = mock(AuditLogRepository.class);
        transactionManager = new RecordingTransactionManager();
        passwordEncoder = spy(new BCryptPasswordEncoder(4));
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        jwtService = new JwtService(
            new JwtProperties(
                "auth-service-test-hmac-sha256-jwt-secret-key-min-32b",
                "documind-ai",
                Duration.ofMinutes(15),
                Duration.ofDays(7)
            ),
            new MockEnvironment(),
            clock
        );
        tokenBlacklistService = mock(TokenBlacklistService.class);
        authService = new AuthService(
            userRepository,
            refreshTokenRepository,
            auditLogRepository,
            transactionManager,
            passwordEncoder,
            jwtService,
            tokenBlacklistService,
            clock
        );
    }

    @Test
    void loginIssuesJwtAndHashedRefreshTokenAndRecordsAuditLog() {
        UserEntity user = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "DocuMind@2026!", Role.DEPARTMENT_MANAGER, true);
        when(userRepository.findByEmailIgnoreCase("manager.hr@documind.ai")).thenReturn(Optional.of(user));
        when(userRepository.lockUserByIdForUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(user));
        when(refreshTokenRepository.save(any(RefreshTokenEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(auditLogRepository.save(any(AuditLogEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        AuthTokenResponse response = authService.login(
            new LoginRequest("  MANAGER.HR@documind.ai ", "DocuMind@2026!"),
            "Mozilla/5.0 " + "x".repeat(600),
            "203.0.113.10"
        );

        assertThat(response.tokenType()).isEqualTo("Bearer");
        assertThat(response.expiresIn()).isEqualTo(900L);
        assertThat(response.refreshExpiresIn()).isEqualTo(Duration.ofDays(7).toSeconds());
        assertThat(response.accessToken()).isNotBlank();
        assertThat(response.refreshToken()).isNotBlank();
        assertThat(response.user().id()).isEqualTo(USER_ID);
        assertThat(response.user().departmentId()).isEqualTo(HR_DEPT_ID);
        assertThat(response.user().departmentCode()).isEqualTo("HR");
        assertThat(response.user().role()).isEqualTo(Role.DEPARTMENT_MANAGER);

        ArgumentCaptor<RefreshTokenEntity> tokenCaptor = ArgumentCaptor.forClass(RefreshTokenEntity.class);
        verify(refreshTokenRepository).save(tokenCaptor.capture());
        RefreshTokenEntity stored = tokenCaptor.getValue();
        assertThat(stored.getTokenHash()).hasSize(64);
        assertThat(stored.getTokenHash()).isEqualTo(RefreshTokenHasher.sha256Hex(response.refreshToken()));
        assertThat(stored.getTokenHash()).isNotEqualTo(response.refreshToken());
        assertThat(stored.getExpiresAt()).isEqualTo(OffsetDateTime.ofInstant(FIXED_NOW.plus(Duration.ofDays(7)), ZoneOffset.UTC));
        assertThat(stored.getUserAgent()).hasSize(512);
        assertThat(stored.getIpAddress()).isEqualTo("203.0.113.10");

        ArgumentCaptor<AuditLogEntity> auditCaptor = ArgumentCaptor.forClass(AuditLogEntity.class);
        verify(auditLogRepository).save(auditCaptor.capture());
        AuditLogEntity audit = auditCaptor.getValue();
        assertThat(audit.getActionType()).isEqualTo(AuditActionType.AUTH_LOGIN);
        assertThat(audit.getStatusCode()).isEqualTo(200);
        assertThat(audit.getUser()).isSameAs(user);
        assertThat(audit.getDepartment()).isSameAs(user.getDepartment());
        assertThat(audit.getQueryText()).isNull();

        InOrder lockOrder = inOrder(userRepository, refreshTokenRepository);
        lockOrder.verify(userRepository).findByEmailIgnoreCase("manager.hr@documind.ai");
        lockOrder.verify(userRepository).lockUserByIdForUpdate(USER_ID);
        lockOrder.verify(userRepository).findWithDepartmentById(USER_ID);
        lockOrder.verify(refreshTokenRepository).save(any(RefreshTokenEntity.class));
    }

    @Test
    void loginRejectsWhenPasswordHashEmailOrActiveStatusMutatesConcurrentlyBeforeSessionPersistence() {
        UserEntity preResetSnapshot = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "OldPass@2026!", Role.DEPARTMENT_MANAGER, true);
        UserEntity postResetSnapshot = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "NewPass@2026!", Role.DEPARTMENT_MANAGER, true);
        when(userRepository.findByEmailIgnoreCase("manager.hr@documind.ai")).thenReturn(Optional.of(preResetSnapshot));
        when(userRepository.lockUserByIdForUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(postResetSnapshot));
        when(auditLogRepository.save(any(AuditLogEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        // 1. Concurrent password reset changed password_hash after BCrypt matched OldPass@2026! -> reject 401 & 0 refresh tokens
        assertThatThrownBy(() -> authService.login(
            new LoginRequest("manager.hr@documind.ai", "OldPass@2026!"),
            "Agent/1",
            "203.0.113.11"
        )).isInstanceOf(InvalidCredentialsException.class);
        verifyNoInteractions(refreshTokenRepository);

        // 2. Concurrent account deactivation changed isActive=false after BCrypt matched -> reject 403 & 0 refresh tokens
        UserEntity deactivatedSnapshot = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "OldPass@2026!", Role.DEPARTMENT_MANAGER, false);
        deactivatedSnapshot.setPasswordHash(preResetSnapshot.getPasswordHash());
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(deactivatedSnapshot));

        assertThatThrownBy(() -> authService.login(
            new LoginRequest("manager.hr@documind.ai", "OldPass@2026!"),
            "Agent/1",
            "203.0.113.11"
        )).isInstanceOf(AccountDisabledException.class);
        verifyNoInteractions(refreshTokenRepository);

        ArgumentCaptor<AuditLogEntity> auditCaptor = ArgumentCaptor.forClass(AuditLogEntity.class);
        verify(auditLogRepository, org.mockito.Mockito.times(2)).save(auditCaptor.capture());
        assertThat(auditCaptor.getAllValues())
            .extracting(AuditLogEntity::getStatusCode)
            .containsExactly(401, 403);

        // 3. Concurrent department transfer (same passwordHash, active) mints JWT with fresh locked department
        UUID itDeptId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        DepartmentEntity itDept = new DepartmentEntity();
        itDept.setId(itDeptId);
        itDept.setCode("IT");
        itDept.setName("Information Technology");
        UserEntity transferredSnapshot = buildUser(USER_ID, itDeptId, "manager.hr@documind.ai", "OldPass@2026!", Role.STANDARD_EMPLOYEE, true);
        transferredSnapshot.setDepartment(itDept);
        transferredSnapshot.setPasswordHash(preResetSnapshot.getPasswordHash());
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(transferredSnapshot));
        when(refreshTokenRepository.save(any(RefreshTokenEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        AuthTokenResponse freshLogin = authService.login(
            new LoginRequest("manager.hr@documind.ai", "OldPass@2026!"),
            "Agent/1",
            "203.0.113.11"
        );
        assertThat(freshLogin.user().departmentId()).isEqualTo(itDeptId);
        assertThat(freshLogin.user().role()).isEqualTo(Role.STANDARD_EMPLOYEE);
        var claims = jwtService.parseAndValidateAccessToken(freshLogin.accessToken());
        assertThat(claims.departmentId()).isEqualTo(itDeptId);
        assertThat(claims.role()).isEqualTo(Role.STANDARD_EMPLOYEE);
    }

    @Test
    void loginRunsDummyBcryptOnUnknownEmailAndAudits401() {
        when(userRepository.findByEmailIgnoreCase("unknown@documind.ai")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.login(
            new LoginRequest("unknown@documind.ai", "WrongPass!"),
            "TestAgent",
            "10.0.0.5"
        )).isInstanceOf(InvalidCredentialsException.class);

        verify(passwordEncoder).matches(eq("WrongPass!"), anyString());
        verifyNoInteractions(refreshTokenRepository);

        ArgumentCaptor<AuditLogEntity> auditCaptor = ArgumentCaptor.forClass(AuditLogEntity.class);
        verify(auditLogRepository).save(auditCaptor.capture());
        assertThat(auditCaptor.getValue().getActionType()).isEqualTo(AuditActionType.AUTH_LOGIN);
        assertThat(auditCaptor.getValue().getStatusCode()).isEqualTo(401);
        assertThat(auditCaptor.getValue().getUser()).isNull();
    }

    @Test
    void loginReturns403ForDisabledUserOnlyWhenPasswordMatchesAnd401WhenPasswordWrong() {
        UserEntity disabledUser = buildUser(USER_ID, HR_DEPT_ID, "disabled@documind.ai", "DocuMind@2026!", Role.STANDARD_EMPLOYEE, false);
        when(userRepository.findByEmailIgnoreCase("disabled@documind.ai")).thenReturn(Optional.of(disabledUser));

        assertThatThrownBy(() -> authService.login(
            new LoginRequest("disabled@documind.ai", "WrongPassword"),
            "TestAgent",
            "10.0.0.5"
        )).isInstanceOf(InvalidCredentialsException.class);

        assertThatThrownBy(() -> authService.login(
            new LoginRequest("disabled@documind.ai", "DocuMind@2026!"),
            "TestAgent",
            "10.0.0.5"
        )).isInstanceOf(AccountDisabledException.class);

        verifyNoInteractions(refreshTokenRepository);
        ArgumentCaptor<AuditLogEntity> auditCaptor = ArgumentCaptor.forClass(AuditLogEntity.class);
        verify(auditLogRepository, org.mockito.Mockito.times(2)).save(auditCaptor.capture());
        assertThat(auditCaptor.getAllValues())
            .extracting(AuditLogEntity::getStatusCode)
            .containsExactly(401, 403);
    }

    @Test
    void refreshRotatesTokenAtomicallyAndPreservesReplacedByHash() {
        UserEntity user = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "DocuMind@2026!", Role.DEPARTMENT_MANAGER, true);
        String rawOld = RefreshTokenHasher.generateOpaqueToken();
        String oldHash = RefreshTokenHasher.sha256Hex(rawOld);

        RefreshTokenEntity existing = new RefreshTokenEntity();
        existing.setId(UUID.randomUUID());
        existing.setUser(user);
        existing.setTokenHash(oldHash);
        existing.setExpiresAt(OffsetDateTime.ofInstant(FIXED_NOW.plus(Duration.ofDays(2)), ZoneOffset.UTC));

        when(refreshTokenRepository.findByTokenHash(oldHash)).thenReturn(Optional.of(existing));
        when(userRepository.lockUserByIdForUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
        when(refreshTokenRepository.findByTokenHashForUpdate(oldHash)).thenReturn(Optional.of(existing));
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(user));
        when(refreshTokenRepository.save(any(RefreshTokenEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        AuthTokenResponse rotated = authService.refresh(new RefreshTokenRequest(rawOld), "Agent/2", "198.51.100.2");

        assertThat(rotated.refreshToken()).isNotBlank().isNotEqualTo(rawOld);
        String newHash = RefreshTokenHasher.sha256Hex(rotated.refreshToken());
        assertThat(existing.getRevokedAt()).isEqualTo(OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC));
        assertThat(existing.getReplacedByHash()).isEqualTo(newHash);

        InOrder lockOrder = inOrder(userRepository, refreshTokenRepository);
        lockOrder.verify(userRepository).lockUserByIdForUpdate(USER_ID);
        lockOrder.verify(refreshTokenRepository).findByTokenHashForUpdate(oldHash);

        ArgumentCaptor<RefreshTokenEntity> savedCaptor = ArgumentCaptor.forClass(RefreshTokenEntity.class);
        verify(refreshTokenRepository).save(savedCaptor.capture());
        assertThat(savedCaptor.getValue().getTokenHash()).isEqualTo(newHash);
    }

    @Test
    void refreshDetectsTokenReuseCommitsDbRevocationAndRevokesAllIssuedAccessTokens() {
        UserEntity user = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "DocuMind@2026!", Role.DEPARTMENT_MANAGER, true);
        String replayedRaw = RefreshTokenHasher.generateOpaqueToken();
        String replayedHash = RefreshTokenHasher.sha256Hex(replayedRaw);

        RefreshTokenEntity rotatedAlready = new RefreshTokenEntity();
        rotatedAlready.setId(UUID.randomUUID());
        rotatedAlready.setUser(user);
        rotatedAlready.setTokenHash(replayedHash);
        rotatedAlready.setExpiresAt(OffsetDateTime.ofInstant(FIXED_NOW.plus(Duration.ofDays(2)), ZoneOffset.UTC));
        rotatedAlready.setRevokedAt(OffsetDateTime.ofInstant(FIXED_NOW.minusSeconds(30), ZoneOffset.UTC));
        rotatedAlready.setReplacedByHash("f".repeat(64));

        when(refreshTokenRepository.findByTokenHash(replayedHash)).thenReturn(Optional.of(rotatedAlready));
        when(userRepository.lockUserByIdForUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
        when(refreshTokenRepository.findByTokenHashForUpdate(replayedHash)).thenReturn(Optional.of(rotatedAlready));
        when(refreshTokenRepository.revokeAllActiveByUserId(eq(USER_ID), any(OffsetDateTime.class))).thenReturn(1);

        assertThatThrownBy(() -> authService.refresh(new RefreshTokenRequest(replayedRaw), "Attacker", "198.51.100.99"))
            .isInstanceOf(InvalidTokenException.class)
            .satisfies(ex -> assertThat(((InvalidTokenException) ex).errorCode())
                .isEqualTo(InvalidTokenException.CODE_REFRESH_TOKEN_REUSED));

        verify(refreshTokenRepository).revokeAllActiveByUserId(eq(USER_ID), any(OffsetDateTime.class));
        verify(tokenBlacklistService).revokeAllUserTokens(USER_ID, Duration.ofMinutes(15));
        assertThat(transactionManager.propagationBehaviors)
            .containsExactly(TransactionDefinition.PROPAGATION_REQUIRED);
        assertThat(transactionManager.commitCount).isEqualTo(1);
    }

    @Test
    void refreshRejectsExpiredRevokedAndDisabledUserTokens() {
        UserEntity user = buildUser(USER_ID, HR_DEPT_ID, "u@documind.ai", "DocuMind@2026!", Role.STANDARD_EMPLOYEE, true);

        String missingRaw = "missing-token";
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex(missingRaw)))
            .thenReturn(Optional.empty());
        when(refreshTokenRepository.findByTokenHashForUpdate(RefreshTokenHasher.sha256Hex(missingRaw)))
            .thenReturn(Optional.empty());
        assertInvalidTokenCode(() -> authService.refresh(new RefreshTokenRequest(missingRaw), null, null),
            InvalidTokenException.CODE_INVALID_TOKEN);

        String loggedOutRaw = "logged-out-token";
        RefreshTokenEntity loggedOut = new RefreshTokenEntity();
        loggedOut.setUser(user);
        loggedOut.setTokenHash(RefreshTokenHasher.sha256Hex(loggedOutRaw));
        loggedOut.setExpiresAt(OffsetDateTime.ofInstant(FIXED_NOW.plusSeconds(300), ZoneOffset.UTC));
        loggedOut.setRevokedAt(OffsetDateTime.ofInstant(FIXED_NOW.minusSeconds(10), ZoneOffset.UTC));
        when(refreshTokenRepository.findByTokenHash(loggedOut.getTokenHash())).thenReturn(Optional.of(loggedOut));
        when(refreshTokenRepository.findByTokenHashForUpdate(loggedOut.getTokenHash())).thenReturn(Optional.of(loggedOut));
        assertInvalidTokenCode(() -> authService.refresh(new RefreshTokenRequest(loggedOutRaw), null, null),
            InvalidTokenException.CODE_TOKEN_REVOKED);

        String expiredRaw = "expired-token";
        RefreshTokenEntity expired = new RefreshTokenEntity();
        expired.setUser(user);
        expired.setTokenHash(RefreshTokenHasher.sha256Hex(expiredRaw));
        expired.setExpiresAt(OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC));
        when(refreshTokenRepository.findByTokenHash(expired.getTokenHash())).thenReturn(Optional.of(expired));
        when(refreshTokenRepository.findByTokenHashForUpdate(expired.getTokenHash())).thenReturn(Optional.of(expired));
        assertInvalidTokenCode(() -> authService.refresh(new RefreshTokenRequest(expiredRaw), null, null),
            InvalidTokenException.CODE_TOKEN_EXPIRED);

        transactionManager.propagationBehaviors.clear();
        transactionManager.commitCount = 0;
        UserEntity disabledUser = buildUser(USER_ID, HR_DEPT_ID, "u@documind.ai", "DocuMind@2026!", Role.STANDARD_EMPLOYEE, false);
        String disabledRaw = "disabled-user-token";
        RefreshTokenEntity validTokenForDisabledUser = new RefreshTokenEntity();
        validTokenForDisabledUser.setUser(disabledUser);
        validTokenForDisabledUser.setTokenHash(RefreshTokenHasher.sha256Hex(disabledRaw));
        validTokenForDisabledUser.setExpiresAt(OffsetDateTime.ofInstant(FIXED_NOW.plusSeconds(600), ZoneOffset.UTC));
        when(refreshTokenRepository.findByTokenHash(validTokenForDisabledUser.getTokenHash()))
            .thenReturn(Optional.of(validTokenForDisabledUser));
        when(refreshTokenRepository.findByTokenHashForUpdate(validTokenForDisabledUser.getTokenHash()))
            .thenReturn(Optional.of(validTokenForDisabledUser));
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(disabledUser));
        assertInvalidTokenCode(() -> authService.refresh(new RefreshTokenRequest(disabledRaw), null, null),
            InvalidTokenException.CODE_INVALID_TOKEN);
        verify(refreshTokenRepository).revokeAllActiveByUserId(eq(USER_ID), any(OffsetDateTime.class));
        assertThat(transactionManager.propagationBehaviors)
            .containsExactly(TransactionDefinition.PROPAGATION_REQUIRED);
        assertThat(transactionManager.commitCount).isEqualTo(1);
    }

    @Test
    void logoutBlacklistsJtiAndRevokesSingleSessionRotatedChainOrAllSessionsAndValidatesBeforeBlacklisting() {
        Instant tokenExp = FIXED_NOW.plus(Duration.ofMinutes(10));
        CustomUserDetails principal = new CustomUserDetails(
            USER_ID,
            HR_DEPT_ID,
            "manager.hr@documind.ai",
            "HR Manager",
            Role.DEPARTMENT_MANAGER,
            "jti-logout-1",
            tokenExp,
            null
        );

        // Cross-user refresh token -> reject 403 AccessDeniedException BEFORE blacklisting caller's jti
        String victimRaw = "victim-refresh-token";
        String victimHash = RefreshTokenHasher.sha256Hex(victimRaw);
        RefreshTokenEntity victimToken = new RefreshTokenEntity();
        victimToken.setUser(buildUser(OTHER_USER_ID, HR_DEPT_ID, "other@documind.ai", "p", Role.STANDARD_EMPLOYEE, true));
        victimToken.setTokenHash(victimHash);
        when(refreshTokenRepository.findByTokenHash(victimHash)).thenReturn(Optional.of(victimToken));

        assertThatThrownBy(() -> authService.logout(principal, new LogoutRequest(victimRaw), "10.0.0.8"))
            .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThat(victimToken.getRevokedAt()).isNull();
        verifyNoInteractions(tokenBlacklistService);

        // Unknown refresh token -> reject 401 BEFORE blacklisting caller's jti
        String unknownRaw = "unknown-refresh-token";
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex(unknownRaw))).thenReturn(Optional.empty());
        assertInvalidTokenCode(
            () -> authService.logout(principal, new LogoutRequest(unknownRaw), "10.0.0.8"),
            InvalidTokenException.CODE_INVALID_TOKEN
        );
        verifyNoInteractions(tokenBlacklistService);

        // Owned active refresh token -> blacklists jti (extending to preview expiry floor) and revokes single session family
        UUID sessionId = UUID.fromString("33333333-3333-3333-3333-333333333333");
        CustomUserDetails sessionPrincipal = new CustomUserDetails(
            USER_ID,
            HR_DEPT_ID,
            "manager.hr@documind.ai",
            "HR Manager",
            Role.DEPARTMENT_MANAGER,
            "jti-logout-1",
            tokenExp,
            sessionId
        );
        String rawOwned = "owned-refresh-token";
        String ownedHash = RefreshTokenHasher.sha256Hex(rawOwned);
        RefreshTokenEntity owned = new RefreshTokenEntity();
        owned.setUser(buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "p", Role.DEPARTMENT_MANAGER, true));
        owned.setSessionId(sessionId);
        owned.setTokenHash(ownedHash);
        when(refreshTokenRepository.findByTokenHash(ownedHash)).thenReturn(Optional.of(owned));
        when(refreshTokenRepository.findByTokenHashForUpdate(ownedHash)).thenReturn(Optional.of(owned));

        authService.logout(sessionPrincipal, new LogoutRequest(rawOwned), "10.0.0.8");

        verify(tokenBlacklistService).blacklist("jti-logout-1", FIXED_NOW.plus(Duration.ofMinutes(15)));
        verify(refreshTokenRepository).revokeAllActiveBySessionId(sessionId, OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC));
        verify(tokenBlacklistService).revokeSession(sessionId, Duration.ofMinutes(15));
        assertThat(owned.getRevokedAt()).isEqualTo(OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC));
        verify(refreshTokenRepository, never()).revokeAllActiveByUserId(any(), any());
        verify(tokenBlacklistService, never()).revokeAllUserTokens(any(), any());

        // Owned already-rotated refresh token (raced in-flight refresh) -> revokes replacement chain in DB AND Redis
        String rawRotated = "rotated-refresh-token";
        String rotatedHash = RefreshTokenHasher.sha256Hex(rawRotated);
        RefreshTokenEntity rotatedOld = new RefreshTokenEntity();
        rotatedOld.setUser(buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "p", Role.DEPARTMENT_MANAGER, true));
        rotatedOld.setTokenHash(rotatedHash);
        rotatedOld.setRevokedAt(OffsetDateTime.ofInstant(FIXED_NOW.minusSeconds(5), ZoneOffset.UTC));
        rotatedOld.setReplacedByHash("a".repeat(64));
        when(refreshTokenRepository.findByTokenHash(rotatedHash)).thenReturn(Optional.of(rotatedOld));
        when(refreshTokenRepository.findByTokenHashForUpdate(rotatedHash)).thenReturn(Optional.of(rotatedOld));

        authService.logout(principal, new LogoutRequest(rawRotated), "10.0.0.8");
        verify(refreshTokenRepository).revokeAllActiveByUserId(USER_ID, OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC));
        verify(tokenBlacklistService).revokeAllUserTokens(USER_ID, Duration.ofMinutes(15));

        // Without refreshToken -> revoke all sessions for caller in DB AND Redis
        authService.logout(principal, null, "10.0.0.8");
        verify(refreshTokenRepository, org.mockito.Mockito.times(2))
            .revokeAllActiveByUserId(USER_ID, OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC));
        verify(tokenBlacklistService, org.mockito.Mockito.times(2))
            .revokeAllUserTokens(USER_ID, Duration.ofMinutes(15));
    }

    @Test
    void loginPropagatesSameSessionIdAcrossRefreshAndChecksRateLimitBeforeBcrypt() {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        AuthService rateLimitedAuthService = new AuthService(
            userRepository,
            refreshTokenRepository,
            auditLogRepository,
            transactionManager,
            passwordEncoder,
            jwtService,
            tokenBlacklistService,
            rateLimitService,
            Duration.ofMinutes(20),
            Clock.fixed(FIXED_NOW, ZoneOffset.UTC)
        );

        // 1. Rate-limit rejection fires BEFORE DB user lookup or BCrypt hashing
        org.mockito.Mockito.doThrow(new RateLimitExceededException(30L, "Too many login attempts"))
            .when(rateLimitService)
            .consumeLoginAttempt("10.0.0.1", "brute@documind.ai", "/api/v1/auth/login");

        assertThatThrownBy(() -> rateLimitedAuthService.login(
            new LoginRequest("Brute@DocuMind.ai", "Pass@2026!"),
            "Agent",
            "10.0.0.1"
        )).isInstanceOf(RateLimitExceededException.class);
        verifyNoInteractions(userRepository, refreshTokenRepository);

        // 2. Normal login + refresh preserves identical sid claim across rotated tokens
        UserEntity user = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "DocuMind@2026!", Role.DEPARTMENT_MANAGER, true);
        when(userRepository.findByEmailIgnoreCase("manager.hr@documind.ai")).thenReturn(Optional.of(user));
        when(userRepository.lockUserByIdForUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(user));
        when(refreshTokenRepository.save(any(RefreshTokenEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        AuthTokenResponse loginRes = rateLimitedAuthService.login(
            new LoginRequest("manager.hr@documind.ai", "DocuMind@2026!"),
            "Agent",
            "10.0.0.2"
        );
        UUID loginSid = jwtService.parseAndValidateAccessToken(loginRes.accessToken()).sessionId();
        assertThat(loginSid).isNotNull();

        ArgumentCaptor<RefreshTokenEntity> savedTokenCaptor = ArgumentCaptor.forClass(RefreshTokenEntity.class);
        verify(refreshTokenRepository).save(savedTokenCaptor.capture());
        assertThat(savedTokenCaptor.getValue().getSessionId()).isEqualTo(loginSid);

        RefreshTokenEntity persisted = savedTokenCaptor.getValue();
        when(refreshTokenRepository.findByTokenHash(persisted.getTokenHash())).thenReturn(Optional.of(persisted));
        when(refreshTokenRepository.findByTokenHashForUpdate(persisted.getTokenHash())).thenReturn(Optional.of(persisted));

        AuthTokenResponse rotatedRes = rateLimitedAuthService.refresh(
            new RefreshTokenRequest(loginRes.refreshToken()),
            "Agent",
            "10.0.0.2"
        );
        assertThat(jwtService.parseAndValidateAccessToken(rotatedRes.accessToken()).sessionId()).isEqualTo(loginSid);

        InOrder refreshOrder = inOrder(rateLimitService, refreshTokenRepository);
        refreshOrder.verify(rateLimitService).consumeRefreshAttempt("10.0.0.2", "/api/v1/auth/refresh");
        refreshOrder.verify(refreshTokenRepository).findByTokenHash(persisted.getTokenHash());

        // 3. Refresh rate-limit rejection fires BEFORE refreshTokenRepository or userRepository lookup
        org.mockito.Mockito.clearInvocations(refreshTokenRepository, userRepository);
        org.mockito.Mockito.doThrow(new RateLimitExceededException(25L, "Too many token refresh attempts"))
            .when(rateLimitService)
            .consumeRefreshAttempt("10.0.0.9", "/api/v1/auth/refresh");

        assertThatThrownBy(() -> rateLimitedAuthService.refresh(
            new RefreshTokenRequest("some-flood-token"),
            "Agent",
            "10.0.0.9"
        )).isInstanceOf(RateLimitExceededException.class);
        verifyNoInteractions(refreshTokenRepository, userRepository);
    }

    @Test
    void getCurrentUserLoadsFreshProfileAndRejectsInactiveUsers() {
        UserEntity active = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "hash", Role.DEPARTMENT_MANAGER, true);
        active.setCreatedAt(OffsetDateTime.ofInstant(FIXED_NOW.minus(Duration.ofDays(30)), ZoneOffset.UTC));
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(active));

        CustomUserDetails principal = new CustomUserDetails(
            USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "HR Manager", Role.DEPARTMENT_MANAGER, "jti", FIXED_NOW, null
        );
        UserProfileResponse profile = authService.getCurrentUser(principal);
        assertThat(profile.id()).isEqualTo(USER_ID);
        assertThat(profile.departmentCode()).isEqualTo("HR");
        assertThat(profile.isActive()).isTrue();

        active.setIsActive(false);
        assertInvalidTokenCode(() -> authService.getCurrentUser(principal), InvalidTokenException.CODE_INVALID_TOKEN);
        assertThatThrownBy(() -> authService.getCurrentUser(null))
            .isInstanceOf(com.documind.exception.AuthenticationRequiredException.class);
    }

    @Test
    void coversLoginRaceMismatchRefreshEdgeBranchesAndLogoutNullPrincipalAndDifferentSessionId() {
        // 1. Login: user password changed concurrently between pre-check and locked TX reload
        UserEntity preUser = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "DocuMind@2026!", Role.DEPARTMENT_MANAGER, true);
        UserEntity changedPwdUser = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "NewPass@2026!", Role.DEPARTMENT_MANAGER, true);
        when(userRepository.findByEmailIgnoreCase("manager.hr@documind.ai")).thenReturn(Optional.of(preUser));
        when(userRepository.lockUserByIdForUpdate(USER_ID)).thenReturn(Optional.of(USER_ID));
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(changedPwdUser));

        assertThatThrownBy(() -> authService.login(
            new LoginRequest("manager.hr@documind.ai", "DocuMind@2026!"), "Agent", "10.0.0.1"
        )).isInstanceOf(com.documind.exception.InvalidCredentialsException.class);

        // 2. Login: user disabled concurrently inside locked TX
        UserEntity disabledInTx = buildUser(USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "DocuMind@2026!", Role.DEPARTMENT_MANAGER, false);
        disabledInTx.setPasswordHash(preUser.getPasswordHash());
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(disabledInTx));
        assertThatThrownBy(() -> authService.login(
            new LoginRequest("manager.hr@documind.ai", "DocuMind@2026!"), "Agent", "10.0.0.1"
        )).isInstanceOf(com.documind.exception.AccountDisabledException.class);

        // 3. Refresh: candidate disappeared before FOR UPDATE lock -> INVALID_TOKEN
        String rawRt = "missing-on-lock-rt";
        String rtHash = RefreshTokenHasher.sha256Hex(rawRt);
        RefreshTokenEntity rtEntity = new RefreshTokenEntity();
        rtEntity.setUser(preUser);
        rtEntity.setTokenHash(rtHash);
        rtEntity.setExpiresAt(OffsetDateTime.ofInstant(FIXED_NOW.plusSeconds(60), ZoneOffset.UTC));
        when(refreshTokenRepository.findByTokenHash(rtHash)).thenReturn(Optional.of(rtEntity));
        when(refreshTokenRepository.findByTokenHashForUpdate(rtHash)).thenReturn(Optional.empty());
        assertInvalidTokenCode(
            () -> authService.refresh(new RefreshTokenRequest(rawRt), "Agent", "10.0.0.1"),
            InvalidTokenException.CODE_INVALID_TOKEN
        );

        // 4. Refresh: expired refresh token -> TOKEN_EXPIRED
        rtEntity.setExpiresAt(OffsetDateTime.ofInstant(FIXED_NOW.minusSeconds(1), ZoneOffset.UTC));
        when(refreshTokenRepository.findByTokenHashForUpdate(rtHash)).thenReturn(Optional.of(rtEntity));
        assertInvalidTokenCode(
            () -> authService.refresh(new RefreshTokenRequest(rawRt), "Agent", "10.0.0.1"),
            InvalidTokenException.CODE_TOKEN_EXPIRED
        );

        // 5. Refresh: user became inactive -> revokes all active tokens & throws INVALID_TOKEN
        rtEntity.setExpiresAt(OffsetDateTime.ofInstant(FIXED_NOW.plusSeconds(60), ZoneOffset.UTC));
        preUser.setIsActive(false);
        when(userRepository.findWithDepartmentById(USER_ID)).thenReturn(Optional.of(preUser));
        assertInvalidTokenCode(
            () -> authService.refresh(new RefreshTokenRequest(rawRt), "Agent", "10.0.0.1"),
            InvalidTokenException.CODE_INVALID_TOKEN
        );
        verify(refreshTokenRepository).revokeAllActiveByUserId(eq(USER_ID), any());

        // 6. Refresh: legacy token with null sessionId generates fresh sid
        preUser.setIsActive(true);
        rtEntity.setSessionId(null);
        rtEntity.setRevokedAt(null);
        when(refreshTokenRepository.save(any(RefreshTokenEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        AuthTokenResponse rotatedNoSid = authService.refresh(new RefreshTokenRequest(rawRt), null, null);
        assertThat(jwtService.parseAndValidateAccessToken(rotatedNoSid.accessToken()).sessionId()).isNotNull();

        // 7. Logout: null principal throws AuthenticationRequiredException
        assertThatThrownBy(() -> authService.logout(null, null, "10.0.0.1"))
            .isInstanceOf(com.documind.exception.AuthenticationRequiredException.class);

        // 8. Logout: caller's principal.sessionId differs from presented tokenSessionId -> revokes both sessions
        UUID tokenSid = UUID.randomUUID();
        UUID callerSid = UUID.randomUUID();
        CustomUserDetails diffSidPrincipal = new CustomUserDetails(
            USER_ID, HR_DEPT_ID, "manager.hr@documind.ai", "HR Manager", Role.DEPARTMENT_MANAGER,
            "jti-diff", FIXED_NOW.plusSeconds(60), callerSid
        );
        RefreshTokenEntity diffSidRt = new RefreshTokenEntity();
        diffSidRt.setUser(preUser);
        diffSidRt.setSessionId(tokenSid);
        diffSidRt.setTokenHash(RefreshTokenHasher.sha256Hex("diff-sid-rt"));
        when(refreshTokenRepository.findByTokenHash(diffSidRt.getTokenHash())).thenReturn(Optional.of(diffSidRt));
        when(refreshTokenRepository.findByTokenHashForUpdate(diffSidRt.getTokenHash())).thenReturn(Optional.of(diffSidRt));

        authService.logout(diffSidPrincipal, new LogoutRequest("diff-sid-rt"), "10.0.0.1");
        verify(tokenBlacklistService).revokeSession(eq(tokenSid), any());
        verify(tokenBlacklistService).revokeSession(eq(callerSid), any());
    }

    private static void assertInvalidTokenCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable, String expectedCode) {
        assertThatThrownBy(callable)
            .isInstanceOf(InvalidTokenException.class)
            .satisfies(ex -> assertThat(((InvalidTokenException) ex).errorCode()).isEqualTo(expectedCode));
    }

    private UserEntity buildUser(UUID id, UUID deptId, String email, String rawPassword, Role role, boolean active) {
        DepartmentEntity dept = new DepartmentEntity();
        dept.setId(deptId);
        dept.setCode("HR");
        dept.setName("Human Resources");

        UserEntity user = new UserEntity();
        user.setId(id);
        user.setDepartment(dept);
        user.setEmail(email);
        user.setFullName("HR Manager");
        user.setPasswordHash(passwordEncoder.encode(rawPassword));
        user.setRole(role);
        user.setIsActive(active);
        return user;
    }

    private static final class RecordingTransactionManager extends AbstractPlatformTransactionManager {

        private final List<Integer> propagationBehaviors = new ArrayList<>();
        private int commitCount;

        @Override
        protected Object doGetTransaction() throws TransactionException {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) throws TransactionException {
            propagationBehaviors.add(definition.getPropagationBehavior());
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) throws TransactionException {
            commitCount++;
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) throws TransactionException {
            // No-op
        }
    }
}
