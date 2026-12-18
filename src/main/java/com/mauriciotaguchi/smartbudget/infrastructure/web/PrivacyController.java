package com.mauriciotaguchi.smartbudget.infrastructure.web;

import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService.ErasureRequest;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService.ExportPage;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class PrivacyController {
    private final PrivacyService privacy;

    public PrivacyController(PrivacyService privacy) {
        this.privacy = privacy;
    }

    @GetMapping("/me/export")
    public ResponseEntity<ExportPage> export(@AuthenticationPrincipal AuthenticatedPrincipal actor,
                                             @RequestParam(defaultValue = "0") int page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=smart-budget-" + page + ".json")
                .body(privacy.export(actor, page));
    }

    @GetMapping("/me/erasure-requests")
    public ResponseEntity<List<ErasureRequest>> requests(@AuthenticationPrincipal AuthenticatedPrincipal actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(privacy.requests(actor));
    }

    @PostMapping("/me/erasure-requests")
    public ResponseEntity<ErasureRequest> request(@AuthenticationPrincipal AuthenticatedPrincipal actor,
                                                  @RequestBody Confirmation body) {
        body.require("REQUEST_ERASURE");
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(privacy.requestErasure(actor));
    }

    @DeleteMapping("/me/erasure-requests/{requestId}")
    public ResponseEntity<Void> withdraw(@AuthenticationPrincipal AuthenticatedPrincipal actor,
                                         @PathVariable UUID requestId) {
        privacy.withdraw(actor, requestId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/admin/privacy/purge-audits")
    public ResponseEntity<PurgeResult> purge(@AuthenticationPrincipal AuthenticatedPrincipal actor,
                                             @RequestBody Confirmation body) {
        body.require("PURGE_EXPIRED_AUDITS");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new PurgeResult(privacy.purgeAuditBatch(actor)));
    }

    public record Confirmation(String confirmation) {
        void require(String expected) {
            if (!expected.equals(confirmation)) throw new IllegalArgumentException("Confirmação obrigatória.");
        }
    }

    public record PurgeResult(int deleted) {}
}
