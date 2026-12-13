package com.localhub.ruledocument;

import com.localhub.ruledocument.client.PythonRuleClient;
import com.localhub.ruledocument.client.RuleClientException;
import com.localhub.ruledocument.dto.RuleProtocol.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PythonRuleClientTest {
    private static final String PROFILE = "text-embedding-v4:1024:chunk-v1";
    private static final String HASH = "ad03a5ffa005d045d54c3a154c22953b358d8b055b3e053f266b1710e0f94499";
    private static final String CHUNK = "f3c8106fdbe5b89b44ddb32bea8c8e0c392b58caf6fc2ddce1dd318610502745";
    private static final String LOGICAL = "91ea6c76-8acb-5333-9bf2-6088474b6df1";
    private static final String PHYSICAL = "cd20f78d-65fb-5270-a786-f89313b0fde8";
    private static final String TEXT = "# Test\n## Section\nBody";
    private final JsonMapper json = JsonMapper.builder().build();
    private HttpServer server;
    private URI base;
    private volatile String path;
    private volatile String token;
    private volatile byte[] body;
    private final AtomicInteger calls = new AtomicInteger();
    private volatile int status = 200;
    private volatile Object reply;
    private volatile boolean slow;
    private PythonRuleClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext("/",exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                path = exchange.getRequestMethod() + " " + exchange.getRequestURI();
                token = exchange.getRequestHeaders().getFirst("X-Internal-Token");
                body = exchange.getRequestBody().readAllBytes();
                byte[] bytes = json.writeValueAsBytes(reply);
                if (status == 307) exchange.getResponseHeaders().set("Location",base + "/redirected");
                exchange.sendResponseHeaders(status,bytes.length);
                if (slow) {
                    try { Thread.sleep(500); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                }
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        client = new PythonRuleClient(json,base,"local-test",PROFILE,3000);
    }

    @AfterEach
    void stop() { server.stop(0); }

    @ParameterizedTest
    @CsvSource({"401,UNAUTHORIZED,false","409,STALE_REVISION,false","409,REVISION_HASH_CONFLICT,false",
            "413,PAYLOAD_TOO_LARGE,false","422,INVALID_RULE_MARKDOWN,false","422,INDEX_PROFILE_MISMATCH,false",
            "422,SNAPSHOT_HASH_MISMATCH,false","503,RULE_SYNC_UNAVAILABLE,true","504,RULE_SYNC_TIMEOUT,true",
            "307,HTTP_307,false"})
    void classifiesWithoutRedirectsOrRawErrors(int http, String code, boolean retryable) {
        status = http;
        reply = java.util.Map.of("errorCode",code,"message","private-markdown");
        var failure = assertThrows(RuleClientException.class,() -> client.preview("a-b",TEXT));
        assertEquals(code,failure.code());
        assertEquals(retryable,failure.retryable());
        assertFalse(failure.getMessage().contains("private-markdown"));
        assertFalse(failure.getMessage().contains("local-test"));
        assertEquals(1,calls.get());
    }

    @Test
    void neverAndFixedProtocolFields() {
        for (var method : PythonRuleClient.class.getDeclaredMethods()) {
            if (java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                assertEquals(Propagation.NEVER,method.getAnnotation(Transactional.class).propagation());
            }
        }
        reply = new Preview("a-b","Test",HASH,1,PROFILE,List.of(
                new Chunk(LOGICAL,"section",0,"Test / Section","knowledge/a-b.md#section",CHUNK)));
        assertEquals(reply,client.preview("a-b",TEXT));
        assertEquals("POST /internal/v1/rules/preview",path);
        assertEquals("local-test",token);
        assertEquals(json.readTree("""
                {"docId":"a-b","markdown":"# Test\\n## Section\\nBody"}
                """),json.readTree(body));
        var request = new SyncRequest(1,0,HASH,PROFILE,List.of(),List.of(new Document("a-b",1,HASH,TEXT)));
        var point = new Point(LOGICAL,PHYSICAL,CHUNK,"a-b");
        var summary = new Summary(1,1,0,1,1,1,0);
        reply = new Prepared(1,HASH,PROFILE,"PREPARED",false,summary,List.of(point));
        assertEquals(reply,client.sync(request));
        assertEquals("POST /internal/v1/rules/sync",path);
        assertEquals(json.readTree("""
                {"revision":1,"baseRevision":0,"snapshotSha256":"%s","indexProfile":"%s","basePointManifest":[],
                 "documents":[{"docId":"a-b","versionNo":1,"contentSha256":"%s","markdown":"# Test\\n## Section\\nBody"}]}
                """.formatted(HASH,PROFILE,HASH)),json.readTree(body));
        reply = new Prepared(2,HASH,PROFILE,"PREPARED",false,summary,List.of(point));
        assertThrows(RuleClientException.class,() -> client.sync(request));
        reply = new Prepared(1,HASH,PROFILE,"ACTIVE",false,summary,List.of(point));
        assertThrows(RuleClientException.class,() -> client.sync(request));
        reply = new GcResult(1,1);
        assertEquals(reply,client.gc(new GcRequest(1,List.of(PHYSICAL))));
        assertEquals("POST /internal/v1/rules/gc",path);
        assertEquals(json.readTree("""
                {"activeRevision":1,"protectedPhysicalPointIds":["%s"]}
                """.formatted(PHYSICAL)),json.readTree(body));
    }

    @Test
    void rejectsUntrustedPreviewHashTitleAndChunkCount() {
        Chunk chunk = new Chunk(LOGICAL,"section",0,"Test / Section","knowledge/a-b.md#section",CHUNK);
        for (Preview invalid : List.of(
                new Preview("a-b","Test","0".repeat(64),1,PROFILE,List.of(chunk)),
                new Preview("a-b","😀".repeat(161),HASH,1,PROFILE,List.of(chunk)),
                new Preview("a-b","Test",HASH,129,PROFILE,java.util.Collections.nCopies(129,chunk)),
                new Preview("a-b","Test",HASH,2,PROFILE,List.of(chunk,chunk)),
                new Preview("another","Test",HASH,1,PROFILE,List.of(chunk)))) {
            reply = invalid;
            assertEquals("INVALID_RULE_RESPONSE",assertThrows(RuleClientException.class,
                    () -> client.preview("a-b",TEXT)).code());
        }
    }

    @Test
    void slowResponseBodyUsesTotalTimeout() {
        slow = true;
        reply = new GcResult(0,0);
        var shortClient = new PythonRuleClient(json,base,"local-test",PROFILE,100);
        var error = assertThrows(RuleClientException.class, () -> shortClient.gc(new GcRequest(1,List.of())));
        assertTrue(error.retryable());
        assertEquals("RULE_SYNC_TIMEOUT",error.code());
    }

    @Test
    void rejectsInvalidDestinationMissingSecretAndOversizedSerializedBody() {
        assertThrows(IllegalArgumentException.class, () -> new PythonRuleClient(json,base.resolve("/evil"),"t",PROFILE,100));
        var blank = new PythonRuleClient(json,base," ",PROFILE,100);
        assertEquals("INTERNAL_TOKEN_NOT_CONFIGURED",assertThrows(RuleClientException.class,
                () -> blank.preview("a-b",TEXT)).code());
        assertEquals("PAYLOAD_TOO_LARGE",assertThrows(RuleClientException.class,
                () -> client.preview("a-b","\n".repeat(1048576))).code());
        assertEquals(0,calls.get());
    }
}
