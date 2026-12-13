package com.localhub.ruledocument;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.ruledocument.client.PythonRuleClient;
import com.localhub.ruledocument.domain.RuleHashes;
import com.localhub.ruledocument.domain.RuleState.*;
import com.localhub.ruledocument.dto.RuleAdmin.*;
import com.localhub.ruledocument.dto.RuleProtocol.*;
import com.localhub.ruledocument.mapper.RuleSyncMapper;
import com.localhub.ruledocument.service.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
@ActiveProfiles("local")
@ContextConfiguration(initializers = RuleIntegrationSupport.IsolatedSchema.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(properties = {
        "localhub.rule-sync.scheduling.enabled=false",
        "localhub.waitlist.maintenance.enabled=false",
        "localhub.waitlist.allocation.enabled=false",
        "localhub.outbox.processing.enabled=false",
        "localhub.outbox.publication.enabled=false",
        "localhub.messaging.rabbitmq.enabled=false",
        "localhub.hot-reservation.enabled=false"
})
abstract class RuleIntegrationSupport {
    static final String PREFIX = "localhub_rule_it_";
    static final String PROFILE = "text-embedding-v4:1024:chunk-v1";
    static final Admin ADMIN = new Admin(1, "0");
    @Autowired JdbcTemplate jdbc;
    @Autowired RuleDocumentServiceImpl docs;
    @Autowired RuleSyncServiceImpl sync;
    @Autowired RuleSyncWorker worker;
    @Autowired RuleSyncMapper tasks;
    @Autowired RuleSnapshots snapshots;
    @Autowired PythonRuleClient python;
    @Autowired RuleTransactions tx;
    @Autowired tools.jackson.databind.json.JsonMapper json;
    volatile int syncStatus;
    volatile int gcStatus;
    volatile boolean corruptManifest;
    volatile GcRequest gc;
    volatile SyncRequest request;
    volatile long revisionAtGc;
    @Autowired HttpServer server;

    @BeforeEach
    void setUp() throws IOException {
        assertTrue(jdbc.queryForObject("SELECT DATABASE()", String.class).matches(PREFIX + "[a-f0-9]{32}"));
        jdbc.update("UPDATE rule_sync_cursor SET active_task_id=NULL,current_revision=0,last_synced_revision=0");
        jdbc.update("DELETE FROM rule_sync_task");
        jdbc.update("DELETE FROM rule_document_version");
        jdbc.update("DELETE FROM rule_document");
        jdbc.update("DELETE FROM app_user");
        jdbc.update("""
                INSERT INTO app_user(id,email,password_hash,display_name,system_role)
                VALUES (1,'rule@example.test','unused','规则管理员','ADMIN')
                """);
        syncStatus = gcStatus = 200;
        server.createContext("/internal/v1/rules/", exchange -> {
            try (exchange) {
                byte[] bytes = exchange.getRequestBody().readAllBytes();
                Object response;
                int status = 200;
                switch (exchange.getRequestURI().getPath()) {
                    case "/internal/v1/rules/preview" -> {
                        var body = json.readValue(bytes, PreviewRequest.class);
                        var hash = RuleHashes.sha256(body.markdown());
                        response = new Preview(body.docId(), "标题", hash, 1, PROFILE,
                                List.of(new Chunk(logical(body.docId()), "part", 0, "标题 / 小节", "source", hash)));
                    }
                    case "/internal/v1/rules/sync" -> {
                        status = syncStatus;
                        request = json.readValue(bytes, SyncRequest.class);
                        List<Point> points = request.documents().stream().map(d ->
                                new Point(logical(d.docId()), key(), corruptManifest ? "0".repeat(64) : d.contentSha256(),
                                        d.docId())).toList();
                        int n = points.size();
                        response = new Prepared(request.revision(), request.snapshotSha256(), PROFILE, "PREPARED", false,
                                new Summary(n,n,0,n,(n+9)/10,n,request.basePointManifest().size()), points);
                    }
                    case "/internal/v1/rules/gc" -> {
                        status = gcStatus;
                        gc = json.readValue(bytes, GcRequest.class);
                        revisionAtGc = tasks.published().revision();
                        response = new GcResult(0, gc.protectedPhysicalPointIds().size());
                    }
                    default -> throw new AssertionError();
                }
                byte[] output = json.writeValueAsBytes(response);
                exchange.sendResponseHeaders(status, output.length);
                exchange.getResponseBody().write(output);
            }
        });
    }

    @org.junit.jupiter.api.AfterEach
    void removeHandler() {
        if (server != null) server.removeContext("/internal/v1/rules/");
    }

    static String logical(String id) {
        return UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)).toString();
    }

    static String key() { return UUID.randomUUID().toString(); }
    static String text(String body) { return "# 标题\n## 小节\n" + body; }

    Version create(String doc) {
        return docs.create(ADMIN, new Create(key(), doc, text("v1")));
    }

    TaskView publish(String doc, int no) {
        return sync.submit(ADMIN, Operation.PUBLISH, doc, no, key());
    }

    void live(String doc) {
        create(doc);
        publish(doc, 1);
        worker.runOnce();
    }

    void expire() {
        assertEquals(1, jdbc.update("UPDATE rule_sync_task SET lease_until=NOW(3)-INTERVAL 1 SECOND WHERE status='RUNNING'"));
    }

    static void conflict(Runnable action) {
        assertEquals(ErrorCode.CONFLICT, assertThrows(BusinessException.class, action::run).getErrorCode());
    }

    static <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return first.call(); });
            var b = executor.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return second.call(); });
            return List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        }
    }

    static class IsolatedSchema implements ApplicationContextInitializer<GenericApplicationContext> {
        @Override
        public void initialize(GenericApplicationContext context) {
            var env = context.getEnvironment();
            URI url = URI.create(env.getRequiredProperty("spring.datasource.url").substring(5));
            String base = "jdbc:mysql://" + url.getRawAuthority() + "/";
            String options = url.getRawQuery() == null ? "" : "?" + url.getRawQuery();
            String user = env.getRequiredProperty("spring.datasource.username");
            String password = env.getRequiredProperty("spring.datasource.password");
            String schema = PREFIX + key().replace("-", "");
            String isolated = base + schema + options;
            var admin = new JdbcTemplate(new DriverManagerDataSource(base + options, user, password));
            admin.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            String drop = "DROP DATABASE `" + schema + "`";
            HttpServer server;
            try {
                var init = new ResourceDatabasePopulator(new ClassPathResource("db/mysql/schema.sql"));
                init.setCommentPrefixes("--", "#");
                init.setSqlScriptEncoding("UTF-8");
                init.execute(new DriverManagerDataSource(isolated, user, password));
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.start();
            } catch (IOException | RuntimeException ex) {
                admin.execute(drop);
                throw new IllegalStateException(ex);
            }
            context.getDefaultListableBeanFactory().registerSingleton("ruleTestServer", server);
            context.getDefaultListableBeanFactory().registerDisposableBean(schema, () -> {
                server.stop(0);
                admin.execute(drop);
            });
            TestPropertyValues.of("spring.datasource.url=" + isolated, "spring.datasource.hikari.jdbc-url=" + isolated,
                    "localhub.jwt.secret-base64=" + Base64.getEncoder().encodeToString(key().getBytes(StandardCharsets.UTF_8)),
                    "localhub.rule-sync.python-base-url=http://127.0.0.1:" + server.getAddress().getPort(),
                    "localhub.rule-sync.index-profile=" + PROFILE, "localhub.rule-sync.internal-token=" + key())
                    .applyTo(context);
        }
    }
}
