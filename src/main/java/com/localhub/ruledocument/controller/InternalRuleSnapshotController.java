package com.localhub.ruledocument.controller;

import com.localhub.ruledocument.config.InternalRuleSecurityConfiguration;
import com.localhub.ruledocument.domain.RuleHashes;
import com.localhub.ruledocument.dto.RuleProtocol.Snapshot;
import com.localhub.ruledocument.service.RuleSnapshots;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class InternalRuleSnapshotController {
    private final RuleSnapshots snapshots;

    @GetMapping(InternalRuleSecurityConfiguration.PATH)
    public ResponseEntity<Snapshot> active(@RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String cached) {
        var current = snapshots.published();
        if (current.revision() == 0) return ResponseEntity.ok(snapshots.read(current));
        String etag = RuleHashes.etag(current.revision(), current.snapshotSha256());
        if (etag.equals(cached)) return ResponseEntity.status(304).eTag(etag).build();
        return ResponseEntity.ok().eTag(etag).body(snapshots.read(current));
    }
}
