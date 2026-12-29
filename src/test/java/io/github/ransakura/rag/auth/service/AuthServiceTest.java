package io.github.ransakura.rag.auth.service;

import io.github.ransakura.rag.auth.dto.AuthResponse;
import io.github.ransakura.rag.auth.dto.LoginRequest;
import io.github.ransakura.rag.auth.dto.RegisterRequest;
import io.github.ransakura.rag.auth.dto.UserView;
import io.github.ransakura.rag.auth.entity.User;
import io.github.ransakura.rag.auth.entity.UserStatus;
import io.github.ransakura.rag.auth.mapper.UserMapper;
import io.github.ransakura.rag.auth.security.JwtService;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private UserMapper userMapper;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private AuthenticationManager authenticationManager;

    @Mock
    private JwtService jwtService;

    @InjectMocks
    private AuthService authService;

    @Test
    void shouldRegisterActiveUserWithEncodedPassword() {
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(passwordEncoder.encode("secret123")).thenReturn("hashed-password");
        when(userMapper.insert(any(User.class))).thenAnswer(invocation -> {
            User user = invocation.getArgument(0);
            user.setId(11L);
            return 1;
        });

        UserView view = authService.register(new RegisterRequest("  alice  ", "secret123"));

        assertEquals(11L, view.id());
        assertEquals("alice", view.username());
        assertEquals(UserStatus.ACTIVE.name(), view.status());
        verify(passwordEncoder).encode("secret123");
    }

    @Test
    void shouldRejectDuplicateUsernameBeforeInsert() {
        when(userMapper.selectCount(any())).thenReturn(1L);

        BizException ex = assertThrows(BizException.class,
                () -> authService.register(new RegisterRequest("alice", "secret123")));

        assertEquals(ErrorCode.CONFLICT.getCode(), ex.getErrorCode().getCode());
        verify(userMapper, never()).insert(any(User.class));
    }

    @Test
    void shouldMapDuplicateKeyRaceToConflict() {
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(passwordEncoder.encode(any())).thenReturn("hash");
        when(userMapper.insert(any(User.class))).thenThrow(new DuplicateKeyException("duplicate"));

        BizException ex = assertThrows(BizException.class,
                () -> authService.register(new RegisterRequest("alice", "secret123")));

        assertEquals(ErrorCode.CONFLICT.getCode(), ex.getErrorCode().getCode());
    }

    @Test
    void shouldReturnTokenWhenLoginSucceeds() {
        User user = activeUser(3L, "alice");
        when(authenticationManager.authenticate(any())).thenReturn(mock(Authentication.class));
        when(userMapper.selectOne(any())).thenReturn(user);
        when(jwtService.generateToken(3L, "alice")).thenReturn("jwt-token");

        AuthResponse response = authService.login(new LoginRequest("alice", "secret123"));

        assertEquals("jwt-token", response.token());
        assertEquals("alice", response.user().username());
        assertEquals(3L, response.user().id());
    }

    @Test
    void shouldHideBadCredentialsAsUnauthorized() {
        when(authenticationManager.authenticate(any())).thenThrow(new BadCredentialsException("bad password"));

        BizException ex = assertThrows(BizException.class,
                () -> authService.login(new LoginRequest("alice", "wrong-password")));

        assertEquals(ErrorCode.UNAUTHORIZED.getCode(), ex.getErrorCode().getCode());
        verify(jwtService, never()).generateToken(any(), any());
    }

    @Test
    void shouldRejectDisabledUserAtLogin() {
        User user = activeUser(3L, "alice");
        user.setStatus(UserStatus.DISABLED.name());
        when(authenticationManager.authenticate(any())).thenReturn(mock(Authentication.class));
        when(userMapper.selectOne(any())).thenReturn(user);

        BizException ex = assertThrows(BizException.class,
                () -> authService.login(new LoginRequest("alice", "secret123")));

        assertEquals(ErrorCode.UNAUTHORIZED.getCode(), ex.getErrorCode().getCode());
    }

    private User activeUser(Long id, String username) {
        User user = new User();
        user.setId(id);
        user.setUsername(username);
        user.setStatus(UserStatus.ACTIVE.name());
        return user;
    }
}
