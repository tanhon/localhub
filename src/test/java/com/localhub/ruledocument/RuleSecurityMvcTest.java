package com.localhub.ruledocument;

import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.ruledocument.config.InternalRuleSecurityConfiguration;
import com.localhub.ruledocument.controller.AdminRuleDocumentController;
import com.localhub.ruledocument.controller.InternalRuleSnapshotController;
import com.localhub.ruledocument.domain.RuleState.Published;
import com.localhub.ruledocument.dto.RuleAdmin.Admin;
import com.localhub.ruledocument.dto.RuleProtocol.*;
import com.localhub.ruledocument.service.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

import static com.localhub.ruledocument.config.InternalRuleSecurityConfiguration.PATH;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = {AdminRuleDocumentController.class,InternalRuleSnapshotController.class},
        properties = "localhub.rule-sync.internal-token=test-internal")
@Import(InternalRuleSecurityConfiguration.class)
class RuleSecurityMvcTest extends JwtMvcTestSupport {
    private static final String TOKEN = "X-Internal-Token";
    private static final String BASE = "/api/admin/rule-documents";
    @MockitoBean RuleDocumentServiceImpl docs;
    @MockitoBean RuleSyncServiceImpl sync;
    @MockitoBean RuleSnapshots snapshots;

    record Route(String path, String body, int status) {}

    static List<Route> routes() {
        String command = "{\"requestId\":\"r1\"}";
        String version = "{\"requestId\":\"r1\",\"versionNo\":1}";
        return List.of(new Route("",null,200),
                new Route("","{\"requestId\":\"r1\",\"docId\":\"a\",\"markdownContent\":\"test\"}",200),
                new Route("/a/versions","{\"requestId\":\"r1\",\"markdownContent\":\"test\"}",200),
                new Route("/a/versions",null,200),new Route("/a/versions/1",null,200),
                new Route("/a/publish",version,202),new Route("/a/rollback",version,202),
                new Route("/a/archive",command,202),new Route("/reconcile",command,202),
                new Route("/sync-tasks/t1",null,200),new Route("/sync-tasks/t1/cancel",command,200),
                new Route("/sync-tasks/t1/retry",command,200));
    }

    @ParameterizedTest
    @MethodSource("routes")
    void allRoutesRequireAdminAndCurrentAccount(Route route) throws Exception {
        HttpMethod verb = route.body == null ? HttpMethod.GET : HttpMethod.POST;
        String url = BASE + route.path;
        mockMvc.perform(request(verb,url).header(TOKEN,"test-internal")).andExpect(status().isUnauthorized());
        for (String role : List.of("USER","ORGANIZER")) {
            mockMvc.perform(request(verb,url).header(HttpHeaders.AUTHORIZATION,"Bearer " + signedTokenForTest(1,List.of(role))))
                    .andExpect(status().isForbidden());
        }
        String jwt = "Bearer " + signedTokenForTest(1,List.of("ADMIN"));
        when(accountVersions.selectEnabledAuthVersion(1L)).thenReturn(1L);
        mockMvc.perform(request(verb,url).header(HttpHeaders.AUTHORIZATION,jwt)).andExpect(status().isUnauthorized());
        verifyNoInteractions(docs,sync);
        when(accountVersions.selectEnabledAuthVersion(1L)).thenReturn(0L);
        var allowed = request(verb,url).header(HttpHeaders.AUTHORIZATION,jwt);
        if (route.body != null) allowed.contentType(MediaType.APPLICATION_JSON).content(route.body);
        mockMvc.perform(allowed).andExpect(status().is(route.status)).andExpect(jsonPath("$.code").value(200));
        if (route.path.equals("/a/archive")) {
            verify(sync).submit(new Admin(1,"0"),com.localhub.ruledocument.domain.RuleState.Operation.ARCHIVE,"a",null,"r1");
        }
    }

    @Test
    void internalTokenNeverFallsBackToJwtOrOtherRoutes() throws Exception {
        String jwt = "Bearer " + signedTokenForTest(1,List.of("ADMIN"));
        mockMvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION,jwt)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(PATH).header(TOKEN,"bad")).andExpect(status().isUnauthorized());
        mockMvc.perform(get(PATH).header(TOKEN,"test-internal","test-internal")).andExpect(status().isUnauthorized());
        for (String path : List.of("/api/internal/unlisted",PATH+"/",PATH+"/x")) {
            mockMvc.perform(get(path).header(TOKEN,"test-internal").header(HttpHeaders.AUTHORIZATION,jwt))
                    .andExpect(status().isForbidden());
        }
        mockMvc.perform(post(PATH).header(TOKEN,"test-internal").header(HttpHeaders.AUTHORIZATION,jwt))
                .andExpect(status().isForbidden());
        mockMvc.perform(head(PATH).header(TOKEN,"test-internal").header(HttpHeaders.AUTHORIZATION,jwt))
                .andExpect(status().isForbidden());
        verifyNoInteractions(snapshots);
    }

    @Test
    void rawUninitializedSnapshotIncludesNullFields() throws Exception {
        var empty = new Published(0,null,null);
        when(snapshots.published()).thenReturn(empty);
        when(snapshots.read(empty)).thenReturn(new Snapshot(false,0,null,null,List.of(),List.of()));
        mockMvc.perform(get(PATH).header(TOKEN,"test-internal")).andExpect(status().isOk())
                .andExpect(header().doesNotExist("ETag")).andExpect(content().json("""
                        {"initialized":false,"revision":0,"snapshotSha256":null,"indexProfile":null,
                         "documents":[],"pointManifest":[]}
                        """,org.springframework.test.json.JsonCompareMode.STRICT));
    }

    @Test
    void etagHitNeverReadsDocumentsOrManifest() throws Exception {
        String hash = "b".repeat(64);
        String etag = "\"rev-8-" + hash + "\"";
        var current = new Published(8,hash,"model:1024:chunk-v1");
        when(snapshots.published()).thenReturn(current);
        mockMvc.perform(get(PATH).header(TOKEN,"test-internal").header("If-None-Match",etag))
                .andExpect(status().isNotModified()).andExpect(header().string("ETag",etag))
                .andExpect(content().string(""));
        verify(snapshots,never()).read(any());
        when(snapshots.read(current)).thenReturn(new Snapshot(true,8,hash,current.indexProfile(),
                List.of(new Document("a",2,hash,"text")),List.of(new Point("l","p",hash,"a"))));
        mockMvc.perform(get(PATH).header(TOKEN,"test-internal").header("If-None-Match","\"rev-7-old\""))
                .andExpect(status().isOk()).andExpect(header().string("ETag",etag))
                .andExpect(jsonPath("$.code").doesNotExist()).andExpect(jsonPath("$.revision").value(8))
                .andExpect(jsonPath("$.documents[0].markdown").value("text"))
                .andExpect(jsonPath("$.pointManifest[0].physicalPointId").value("p"));
    }
}
