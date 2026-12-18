package com.mauriciotaguchi.smartbudget.infrastructure.web;

import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService.ErasureRequest;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyExportService;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyExportService.ExportPage;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService.Page;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService.HolderEvent;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService.Review;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService.ReviewEvent;
import jakarta.servlet.http.HttpServletResponse;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class PrivacyController {
    private final PrivacyService privacy;
    private final PrivacyExportService exports;

    public PrivacyController(PrivacyService privacy, PrivacyExportService exports) {
        this.exports = exports;
        this.privacy = privacy;
    }

    @GetMapping("/me/export")
    public ResponseEntity<ExportPage> export(@AuthenticationPrincipal AuthenticatedPrincipal actor,
                                             @RequestParam(defaultValue = "0") int page,
                                             @RequestHeader(value = PrivacyExportService.SNAPSHOT, required = false)
                                             String snapshot) {
        var result = exports.page(actor, page, snapshot);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=smart-budget-" + page + ".json")
                .header(PrivacyExportService.SNAPSHOT, result.anchor())
                .body(result.body());
    }

    @GetMapping(value = "/me/export/full", produces = "application/json")
    public void full(@AuthenticationPrincipal AuthenticatedPrincipal actor, HttpServletResponse response)
            throws IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=smart-budget.json");
        response.setContentType("application/json");
        exports.full(actor, response.getOutputStream());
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

    @GetMapping("/me/erasure-requests/history")
    public ResponseEntity<Page<HolderEvent>> history(@AuthenticationPrincipal AuthenticatedPrincipal actor,
                                                    @RequestParam(defaultValue = "0") int page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(privacy.history(actor, page));
    }

    @GetMapping("/admin/privacy/erasure-requests")
    public ResponseEntity<Page<Review>> queue(@AuthenticationPrincipal AuthenticatedPrincipal actor,
                                              @RequestParam(defaultValue = "0") int page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(privacy.queue(actor, page));
    }

    @GetMapping("/admin/privacy/erasure-requests/{requestId}/history")
    public ResponseEntity<Page<ReviewEvent>> reviewHistory(@AuthenticationPrincipal AuthenticatedPrincipal actor,
                                                            @PathVariable UUID requestId,
                                                            @RequestParam(defaultValue = "0") int page) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(privacy.reviewHistory(actor, requestId, page));
    }

    @PostMapping("/admin/privacy/erasure-requests/{requestId}/claim")
    public ResponseEntity<Review> claim(@AuthenticationPrincipal AuthenticatedPrincipal actor,
                                         @PathVariable UUID requestId, @RequestBody Claim body) {
        new Confirmation(body.confirmation()).require("CLAIM_REVIEW");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(privacy.claim(actor, requestId, version(body.expectedVersion())));
    }

    @PostMapping("/admin/privacy/erasure-requests/{requestId}/decision")
    public ResponseEntity<ReviewEvent> decision(@AuthenticationPrincipal AuthenticatedPrincipal actor,
                                                @PathVariable UUID requestId, @RequestBody Decision body) {
        new Confirmation(body.confirmation()).require("RECORD_DECISION");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(privacy.decide(actor, requestId, version(body.expectedVersion()), body.decision(), body.reasonCode()));
    }

    private static int version(JsonNode value) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
            throw new IllegalArgumentException("Informe a versão inteira da fila.");
        }
        return value.intValue();
    }

    public record Claim(String confirmation, JsonNode expectedVersion) {}
    public record Decision(String confirmation, JsonNode expectedVersion, String decision, String reasonCode) {}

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
