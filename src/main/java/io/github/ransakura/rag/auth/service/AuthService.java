package io.github.ransakura.rag.auth.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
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
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AuthService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final JwtService jwtService;

    @Transactional(rollbackFor = Exception.class)
    public UserView register(RegisterRequest request) {
        String username = request.username().trim();
        Long existing = userMapper.selectCount(Wrappers.<User>lambdaQuery().eq(User::getUsername, username));
        if (existing != null && existing > 0) {
            throw new BizException(ErrorCode.CONFLICT, "用户名已存在");
        }
        User user = new User();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        user.setStatus(UserStatus.ACTIVE.name());
        try {
            userMapper.insert(user);
        } catch (DuplicateKeyException ex) {
            throw new BizException(ErrorCode.CONFLICT, "用户名已存在");
        }
        return UserView.from(user);
    }

    public AuthResponse login(LoginRequest request) {
        String username = request.username().trim();
        try {
            authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(username, request.password()));
        } catch (AuthenticationException ex) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "用户名或密码错误");
        }
        User user = userMapper.selectOne(Wrappers.<User>lambdaQuery().eq(User::getUsername, username));
        if (user == null || !UserStatus.ACTIVE.name().equals(user.getStatus())) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "用户名或密码错误");
        }
        String token = jwtService.generateToken(user.getId(), user.getUsername());
        return new AuthResponse(token, UserView.from(user));
    }

    public UserView me(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null || !UserStatus.ACTIVE.name().equals(user.getStatus())) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "未登录或 token 已失效");
        }
        return UserView.from(user);
    }
}
