package com.localhub.ruledocument;

import com.localhub.auth.support.JwtMvcTestSupport;
import com.localhub.ruledocument.config.InternalRuleSecurityConfiguration;
import com.localhub.ruledocument.controller.InternalRuleSnapshotController;
import com.localhub.ruledocument.service.RuleSnapshots;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = InternalRuleSnapshotController.class, properties = "localhub.rule-sync.internal-token=")
@Import(InternalRuleSecurityConfiguration.class)
class InternalRuleSecurityConfigurationTest extends JwtMvcTestSupport {
    @MockitoBean RuleSnapshots snapshots;

    @Test
    void unconfiguredTokenFailsClosed() throws Exception {
        mockMvc.perform(get(InternalRuleSecurityConfiguration.PATH).header("X-Internal-Token","any"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(snapshots);
    }
}
