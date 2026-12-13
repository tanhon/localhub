package com.localhub.ruledocument;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.ruledocument.client.PythonRuleClient;
import com.localhub.ruledocument.client.RuleClientException;
import com.localhub.ruledocument.domain.RuleState.*;
import com.localhub.ruledocument.dto.RuleAdmin.Admin;
import com.localhub.ruledocument.dto.RuleAdmin.Create;
import com.localhub.ruledocument.mapper.RuleDocumentMapper;
import com.localhub.ruledocument.service.RuleDocumentServiceImpl;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.localhub.ruledocument.domain.RuleHashes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuleContractTest {
    private static final String PROFILE = "text-embedding-v4:1024:chunk-v1";

    @Test
    void rawUtf8BytesAndSlugAreCheckedBeforePreview() {
        var python = mock(PythonRuleClient.class);
        var documents = new RuleDocumentServiceImpl(mock(RuleDocumentMapper.class), null, null, python, null, null);
        var admin = new Admin(1,"0");
        String limit = "中".repeat(21845) + "a";
        for (String slug : List.of("-invalid","_bad","Upper","x/y","x".repeat(65))) {
            assertEquals(ErrorCode.UNPROCESSABLE_ENTITY,assertThrows(BusinessException.class,
                    () -> documents.create(admin,new Create("r",slug,"text"))).getErrorCode());
        }
        assertEquals(ErrorCode.PAYLOAD_TOO_LARGE,assertThrows(BusinessException.class,
                () -> documents.create(admin,new Create("r","a",limit + " "))).getErrorCode());
        verifyNoInteractions(python);
        String valid = "a".repeat(64);
        when(python.preview(valid,limit)).thenThrow(new RuleClientException("INVALID_RULE_MARKDOWN",false));
        assertThrows(RuleClientException.class, () -> documents.create(admin,new Create("r",valid,limit)));
        verify(python).preview(valid,limit);
    }

    @Test
    void vectorsFromPythonChunking() {
        String normalized = normalize("\u0085\u00a0# 预约😀\r\n## 说明\r正文\u202f");
        assertEquals("# 预约😀\n## 说明\n正文", normalized);
        String hash = sha256(normalized);
        assertEquals("7e587bbb06bc2aee4bda144de545433f93f3c6000bae9f884331c571e9fe2768",hash);
        Entry z = new Entry("z_9",23,hash,30,1);
        Entry a = new Entry("a-b",1,sha256(normalize("# Test\r\n## Section\r\nBody")),22,1);
        assertEquals("ad03a5ffa005d045d54c3a154c22953b358d8b055b3e053f266b1710e0f94499",a.contentSha256());
        assertEquals("96554f858277b24bcf78d3c77fd00fc7650858624a241451f775422dd63522ba",snapshot(PROFILE,List.of(z)));
        String both = snapshot(PROFILE,List.of(z,a));
        assertEquals("36ae9633f78ff0ca078a114bc38e8d4cddad8646642e32e6658a0d0e63c1cee3",both);
        assertEquals(snapshot(PROFILE,List.of(a,z)),both);
        assertEquals("\"rev-8-" + both + "\"",etag(8,both));
    }

    @Test
    void snapshotLimitsAreInclusiveAndLastDocumentCannotBeRemoved() {
        assertEquals(ErrorCode.CONFLICT,assertThrows(BusinessException.class,() -> snapshot(PROFILE,List.of())).getErrorCode());
        assertDoesNotThrow(() -> snapshot(PROFILE,entries(32,32768,16)));
        for (var entries : List.of(entries(33,100,1),entries(32,32769,1),entries(32,100,17))) {
            assertEquals(ErrorCode.PAYLOAD_TOO_LARGE,assertThrows(BusinessException.class,
                    () -> snapshot(PROFILE,entries)).getErrorCode());
        }
    }

    private List<Entry> entries(int n, int bytes, int chunks) {
        return java.util.stream.IntStream.range(0,n)
                .mapToObj(i -> new Entry("doc-"+i,1,"0".repeat(64),bytes,chunks)).toList();
    }

    @Test
    void onlyDraftCanPublishAndOnlySupersededCanBeCopied() {
        for (VersionStatus state : VersionStatus.values()) {
            for (Operation op : Operation.values()) {
                if (state == VersionStatus.DRAFT && op == Operation.PUBLISH
                        || state == VersionStatus.SUPERSEDED && op == Operation.ROLLBACK
                        || state == VersionStatus.ACTIVE && op == Operation.ARCHIVE) {
                    assertDoesNotThrow(() -> state.requireSource(op));
                } else {
                    assertThrows(BusinessException.class, () -> state.requireSource(op));
                }
            }
        }
        var archived = new Head(1,"a","title","ARCHIVED",null,2,null);
        assertThrows(BusinessException.class,archived::requireWritable);
    }

    @Test
    void manualControlNeverReopensTerminalVersionsOrStealsLeases() {
        for (var state : TaskStatus.values()) {
            for (boolean cancel : List.of(true,false)) {
                if (state == TaskStatus.RETRY_WAIT || (state == TaskStatus.PENDING && cancel)) {
                    assertDoesNotThrow(() -> state.requireControl(cancel));
                } else {
                    assertThrows(BusinessException.class, () -> state.requireControl(cancel));
                }
            }
        }
    }
}
