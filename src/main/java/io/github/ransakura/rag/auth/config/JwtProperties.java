package io.github.ransakura.rag.auth.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@Getter
@Setter
@ConfigurationProperties(prefix = "security.jwt")
public class JwtProperties {

    /**
     * HMAC-SHA256 密钥，来自环境变量 JWT_SECRET，至少 32 字节。
     */
    private String secret;

    /**
     * Token 有效期，支持 Spring Boot Duration 写法（如 24h）。
     */
    private Duration expire = Duration.ofHours(24);
}
