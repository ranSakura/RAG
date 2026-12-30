package io.github.ransakura.rag.integration;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 集成测试环境：每个测试类启动一套全新的 MySQL / RabbitMQ / Elasticsearch 容器与临时存储目录。
 *
 * <p>镜像版本与仓库 {@code docker-compose.yml} 保持一致：
 * mysql:8.0、rabbitmq:3.13-management-alpine、elasticsearch:8.11.4。</p>
 *
 * <p>注意：每个测试类都会重新创建环境（不复用容器），这样不同测试类的
 * {@code app.embedding.mock-failure-count} 等配置互不影响；代价是单个测试类约 30~60 秒的容器启动时间。</p>
 */
final class TestEnvironment {

    static final String MYSQL_IMAGE = "mysql:8.0";
    static final String RABBITMQ_IMAGE = "rabbitmq:3.13-management-alpine";
    static final String ELASTICSEARCH_IMAGE = "docker.elastic.co/elasticsearch/elasticsearch:8.11.4";

    static final String DATABASE_NAME = "rag_kb";
    static final String DATABASE_USERNAME = "rag";
    static final String DATABASE_PASSWORD = "rag123456";

    /** 仅用于集成测试的假 JWT 密钥（>= 32 字节），与任何真实密钥无关。 */
    static final String JWT_SECRET = "integration-test-only-jwt-secret-0123456789abcdef";
    static final String JWT_EXPIRE = "1h";

    /** 集成测试专用索引名，避免和本地开发索引冲突；启动时由应用自动创建。 */
    static final String ELASTICSEARCH_INDEX = "kb_chunks_it";

    private static final AtomicReference<TestEnvironment> CURRENT = new AtomicReference<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            TestEnvironment current = CURRENT.getAndSet(null);
            if (current != null) {
                current.closeQuietly();
            }
        }, "rag-it-shutdown"));
    }

    private final MySQLContainer mysql;
    private final RabbitMQContainer rabbitmq;
    private final ElasticsearchContainer elasticsearch;
    private final Path storageDir;
    private volatile boolean closed;

    private TestEnvironment() {
        try {
            this.storageDir = Files.createTempDirectory("rag-it-storage-");
        } catch (IOException ex) {
            throw new UncheckedIOException("无法创建集成测试临时存储目录", ex);
        }
        this.mysql = new MySQLContainer(DockerImageName.parse(MYSQL_IMAGE))
                .withDatabaseName(DATABASE_NAME)
                .withUsername(DATABASE_USERNAME)
                .withPassword(DATABASE_PASSWORD)
                .withStartupTimeout(Duration.ofMinutes(3));
        this.rabbitmq = new RabbitMQContainer(DockerImageName.parse(RABBITMQ_IMAGE))
                .withStartupTimeout(Duration.ofMinutes(3));
        this.elasticsearch = new ElasticsearchContainer(DockerImageName.parse(ELASTICSEARCH_IMAGE))
                // ES 8 镜像默认开启安全认证；本项目使用普通 HTTP RestClient，集成测试关闭安全即可，
                // 避免应用只配 http:// 却在启动时收到 HTTPS 响应/连接被关闭。
                .withEnv("xpack.security.enabled", "false")
                .withStartupTimeout(Duration.ofMinutes(3));

        boolean started = false;
        try {
            elasticsearch.start();
            mysql.start();
            rabbitmq.start();
            started = true;
        } finally {
            if (!started) {
                stop(elasticsearch);
                stop(rabbitmq);
                stop(mysql);
                deleteRecursively(storageDir);
            }
        }
    }

    /**
     * 关闭上一套环境（如果有）并启动一套全新的容器环境。
     * 由 {@code @DynamicPropertySource} 在 Spring 上下文创建前调用。
     */
    static synchronized TestEnvironment startFresh() {
        TestEnvironment previous = CURRENT.getAndSet(null);
        if (previous != null) {
            previous.closeQuietly();
        }
        TestEnvironment environment = new TestEnvironment();
        CURRENT.set(environment);
        return environment;
    }

    static TestEnvironment current() {
        TestEnvironment environment = CURRENT.get();
        if (environment == null) {
            throw new IllegalStateException("集成测试环境尚未启动");
        }
        return environment;
    }

    String jdbcUrl() {
        return "jdbc:mysql://" + mysql.getHost() + ":" + mysql.getMappedPort(3306) + "/" + DATABASE_NAME
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
                + "&useSSL=false&allowPublicKeyRetrieval=true";
    }

    String amqpHost() {
        return rabbitmq.getHost();
    }

    int amqpPort() {
        return rabbitmq.getAmqpPort();
    }

    String amqpUsername() {
        return rabbitmq.getAdminUsername();
    }

    String amqpPassword() {
        return rabbitmq.getAdminPassword();
    }

    String elasticsearchUrl() {
        // Testcontainers 2.x 的 getHttpHostAddress() 返回 host:port（不带 scheme），
        // 而 Spring RestClient 的 spring.elasticsearch.uris 与测试内的原生 HttpClient 都要求完整 URL。
        return "http://" + elasticsearch.getHttpHostAddress();
    }

    Path storageDir() {
        return storageDir;
    }

    String describe() {
        return "mysql=" + mysql.getJdbcUrl()
                + ", rabbitmq=" + amqpHost() + ":" + amqpPort()
                + ", elasticsearch=" + elasticsearchUrl()
                + ", storage=" + storageDir;
    }

    void closeQuietly() {
        if (closed) {
            return;
        }
        closed = true;
        stop(elasticsearch);
        stop(rabbitmq);
        stop(mysql);
        deleteRecursively(storageDir);
        CURRENT.compareAndSet(this, null);
    }

    private static void stop(AutoCloseable container) {
        if (container == null) {
            return;
        }
        try {
            container.close();
        } catch (Exception ignored) {
            // 测试收尾阶段忽略停止异常，避免掩盖真正的测试失败
        }
    }

    private static void deleteRecursively(Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响测试结论
                }
            });
        } catch (IOException ignored) {
            // 临时目录清理失败不影响测试结论
        }
    }

    @Override
    public String toString() {
        return "TestEnvironment{" + describe() + "}";
    }
}
