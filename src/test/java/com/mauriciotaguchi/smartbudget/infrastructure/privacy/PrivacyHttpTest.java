package com.mauriciotaguchi.smartbudget.infrastructure.privacy;

import com.jayway.jsonpath.JsonPath;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import com.mauriciotaguchi.smartbudget.infrastructure.security.OpaqueTokenService;
import com.mauriciotaguchi.smartbudget.infrastructure.security.PrincipalRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "app.privacy.audit-retention-days=10"})
class PrivacyHttpTest {
    private static final String ADMIN = new OpaqueTokenService().generate();
    private static final String DATABASE = "jdbc:h2:mem:privacy_" + UUID.randomUUID();
    private static final String OWN = "/me/erasure-requests";
    private static final String QUEUE = "/admin/privacy/erasure-requests";
    private static final String EXPORT = "/me/export";
    private static final String REQUEST = "{\"confirmation\":\"REQUEST_ERASURE\"}";
    private static final String CLAIM = "{\"confirmation\":\"CLAIM_REVIEW\",\"expectedVersion\":0}";
    private static final String APPROVE = """
            {"confirmation":"RECORD_DECISION","expectedVersion":1,
             "decision":"APPROVED","reasonCode":"NO_RETENTION_REQUIRED"}
            """;
    private static final HttpClient HTTP = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5)).build();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> DATABASE);
        registry.add("app.security.bootstrap-admin-token", () -> ADMIN);
    }

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PrivacyExportService exports;
    private Account owner;
    private Account reviewer;

    @BeforeEach
    void accounts() throws Exception {
        owner = create("USER");
        reviewer = create("ADMIN");
    }

    @Test
    void deletingOneOf101RecordsInvalidatesTheContinuationBeforeAnyRowCanBeSkipped() throws Exception {
        seed(101);
        var first = get(EXPORT, owner.token());
        String anchor = first.headers().firstValue(PrivacyExportService.SNAPSHOT).orElseThrow();
        assertThat(anchor).matches("[0-9a-f]{64}");
        assertThat(rows(first.body(), "transactions")).hasSize(100);
        var second = send(request("GET", EXPORT + "?page=1", owner.token(), null, anchor));
        assertThat(rows(second.body(), "transactions")).hasSize(1);
        assertThat(get(EXPORT + "?page=1", owner.token()).statusCode()).isEqualTo(428);
        assertThat(send(request("GET", EXPORT + "?page=1", reviewer.token(), null, anchor)).statusCode()).isEqualTo(409);
        String transaction = JsonPath.read(first.body(), "$.transactions[0].id");
        assertThat(send(request("DELETE", "/transactions/" + transaction, owner.token(), null, null))
                .statusCode()).isEqualTo(204);
        var stale = send(request("GET", EXPORT + "?page=1", owner.token(), null, anchor));
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(stale.body()).doesNotContain("transactions", transaction);
        var restarted = get(EXPORT, owner.token());
        assertThat(rows(restarted.body(), "transactions")).hasSize(100);
        assertThat(restarted.body()).contains("item-100").doesNotContain(transaction);
        String next = restarted.headers().firstValue(PrivacyExportService.SNAPSHOT).orElseThrow();
        // A replacement with the same row count must also invalidate the anchor.
        jdbc.update("UPDATE financial_transactions SET description = 'changed' WHERE owner_id = ?", owner.id());
        assertThat(send(request("GET", EXPORT + "?page=1", owner.token(), null, next)).statusCode()).isEqualTo(409);
    }

    @Test
    void fullExportIsOwnerScopedAndUsesOneSnapshotAcrossBatches() throws Exception {
        seed(205);
        String path = EXPORT + "/full";
        assertThat(get(path, null).statusCode()).isEqualTo(401);
        var full = get(path, owner.token());
        assertThat(full.statusCode()).isEqualTo(200);
        assertThat(full.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(full.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
        assertThat(full.body()).contains("\"complete\":true").doesNotContain(owner.token(), "tokenHash", "keyHash");
        assertThat(rows(full.body(), "transactions")).hasSize(205);
        assertThat(rows(get(path, reviewer.token()).body(), "transactions")).isEmpty();

        var changed = new AtomicBoolean();
        var output = new ByteArrayOutputStream() {
            @Override public void write(byte[] data, int offset, int length) {
                if (changed.compareAndSet(false, true)) {
                    // Commit on a second connection while the first batch is being delivered.
                    int deleted = CompletableFuture.supplyAsync(() -> jdbc.update(
                            "DELETE FROM financial_transactions WHERE owner_id = ? AND description = 'item-204'",
                            owner.id())).orTimeout(10, TimeUnit.SECONDS).join();
                    assertThat(deleted).isOne();
                }
                super.write(data, offset, length);
            }
        };
        var actor = new AuthenticatedPrincipal(owner.id(), "owner", PrincipalRole.USER,
                new OpaqueTokenService().hash(owner.token()));
        exports.full(actor, output);
        assertThat(changed).isTrue();
        assertThat(rows(output.toString(StandardCharsets.UTF_8), "transactions")).hasSize(205);
        assertThat(rows(get(path, owner.token()).body(), "transactions")).hasSize(204);
    }

    @Test
    void onlyTheAssignedIndependentReviewerCanDecideAndTheHolderCanFollowTheDecision() throws Exception {
        seed(1);
        String id = JsonPath.read(post(OWN, owner.token(), REQUEST).body(), "$.requestId");
        String path = QUEUE + "/" + id;
        String claim = path + "/claim";
        String decision = path + "/decision";
        assertThat(get(QUEUE, owner.token()).statusCode()).isEqualTo(403);
        assertThat(get(QUEUE, ADMIN).body()).contains(id, owner.id().toString()).doesNotContain("item-0", owner.token());
        assertThat(post(claim, owner.token(), CLAIM).statusCode()).isEqualTo(403);
        assertThat(post(claim, ADMIN, CLAIM.replace(",\"expectedVersion\":0", "")).statusCode()).isEqualTo(400);
        for (String invalid : List.of("0.9", "true", "\"0\"", "-1", "2147483648", "null")) {
            assertThat(post(claim, ADMIN, CLAIM.replace(":0", ":" + invalid)).statusCode()).isEqualTo(400);
        }
        assertThat(post(decision, ADMIN, APPROVE).statusCode()).isEqualTo(409);
        assertThat(post(claim, reviewer.token(), CLAIM).statusCode()).isEqualTo(200);
        assertThat(post(claim, ADMIN, CLAIM.replace(":0", ":1")).statusCode()).isEqualTo(409);
        assertThat(post(decision, ADMIN, APPROVE).statusCode()).isEqualTo(403);
        assertThat(post(decision, reviewer.token(), APPROVE.replace(",\"expectedVersion\":1", ""))
                .statusCode()).isEqualTo(400);
        for (String invalid : List.of("1.1", "true", "\"1\"", "-1", "2147483648", "null")) {
            assertThat(post(decision, reviewer.token(), APPROVE.replace(":1", ":" + invalid))
                    .statusCode()).isEqualTo(400);
        }
        assertThat(post(decision, reviewer.token(), APPROVE.replace(":1", ":0")).statusCode()).isEqualTo(409);
        assertThat(post(decision, reviewer.token(), APPROVE.replace("NO_RETENTION_REQUIRED", "private note"))
                .statusCode()).isEqualTo(400);

        oldAudit();
        var approval = async(decision, reviewer.token(), APPROVE);
        var purge = async("/admin/privacy/purge-audits", ADMIN, "{\"confirmation\":\"PURGE_EXPIRED_AUDITS\"}");
        assertThat(approval.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        assertThat(purge.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        assertThat(post(decision, reviewer.token(), APPROVE).statusCode()).isEqualTo(404);
        assertThat(get(OWN, owner.token()).body()).isEqualTo("[]");
        assertThat(get(path + "/history", owner.token()).statusCode()).isEqualTo(403);
        var events = get(path + "/history", ADMIN);
        assertThat(rows(events.body(), "items")).hasSize(3);
        assertThat(events.body()).contains(reviewer.id().toString(), "REQUESTED_BY_HOLDER", "CLAIMED", "APPROVED");
        var history = get(OWN + "/history", owner.token());
        assertThat(history.body()).contains("APPROVED", id).doesNotContain("actorId", reviewer.id().toString());
        assertThat(get(OWN + "/history", reviewer.token()).body()).doesNotContain(id);
        var full = get(EXPORT + "/full", owner.token());
        assertThat(rows(full.body(), "erasureHistory")).hasSize(3);
        assertThat(rows(full.body(), "auditHolds")).hasSize(1);
        assertThat(rows(get(EXPORT, owner.token()).body(), "auditHolds")).hasSize(1);
        assertThat(rows(full.body(), "audits")).hasSize(1);
        assertThat(rows(full.body(), "transactions")).hasSize(1);
        assertThat(full.body()).doesNotContain(reviewer.id().toString());
    }

    @Test
    void concurrentClaimsHaveOneWinnerAndAnInactiveReviewerCanBeReplaced() throws Exception {
        Account peer = create("ADMIN");
        String id = JsonPath.read(post(OWN, owner.token(), REQUEST).body(), "$.requestId");
        String path = QUEUE + "/" + id;
        var first = async(path + "/claim", peer.token(), CLAIM);
        var second = async(path + "/claim", reviewer.token(), CLAIM);
        int one = first.get(15, TimeUnit.SECONDS).statusCode();
        int two = second.get(15, TimeUnit.SECONDS).statusCode();
        assertThat(List.of(one, two)).containsExactlyInAnyOrder(200, 409);
        Account winner = one == 200 ? peer : reviewer;
        Account next = one == 200 ? reviewer : peer;
        assertThat(post("/admin/principals/" + winner.id() + "/revoke", ADMIN, null).statusCode()).isEqualTo(204);
        assertThat(post(path + "/claim", next.token(), CLAIM.replace(":0", ":1")).statusCode()).isEqualTo(200);
        var decision = post(path + "/decision", next.token(), APPROVE.replace(":1", ":2")
                .replace("APPROVED", "DENIED").replace("NO_RETENTION_REQUIRED", "LEGAL_OBLIGATION"));
        assertThat(decision.statusCode()).isEqualTo(200);
        assertThat(rows(get(path + "/history", ADMIN).body(), "items")).hasSize(4);
        String ownId = JsonPath.read(post(OWN, next.token(), REQUEST).body(), "$.requestId");
        assertThat(post(QUEUE + "/" + ownId + "/claim", next.token(), CLAIM).statusCode()).isEqualTo(403);
    }

    @Test
    void simultaneousDecisionsLeaveOnlyOneDecisionAndOneHold() throws Exception {
        String id = JsonPath.read(post(OWN, owner.token(), REQUEST).body(), "$.requestId");
        String path = QUEUE + "/" + id;
        assertThat(post(path + "/claim", reviewer.token(), CLAIM).statusCode()).isEqualTo(200);
        var approval = async(path + "/decision", reviewer.token(), APPROVE);
        var denial = async(path + "/decision", reviewer.token(), APPROVE.replace("APPROVED", "DENIED")
                .replace("NO_RETENTION_REQUIRED", "ACTIVE_DISPUTE"));
        assertThat(List.of(approval.get(15, TimeUnit.SECONDS).statusCode(),
                denial.get(15, TimeUnit.SECONDS).statusCode())).containsExactlyInAnyOrder(200, 404);
        assertThat(rows(get(path + "/history", ADMIN).body(), "items")).hasSize(3);
        assertThat(rows(get(EXPORT, owner.token()).body(), "auditHolds")).hasSize(1);
    }

    private void oldAudit() {
        jdbc.update("""
                INSERT INTO ai_interactions (owner_id, channel, mode, status, created_at)
                VALUES (?, 'TEXT', 'demo', 'SUCCESS', ?)
                """, owner.id(), OffsetDateTime.now().minusDays(12));
    }

    private void seed(int count) {
        LocalDateTime time = LocalDateTime.of(2026, 1, 1, 0, 0);
        for (int i = 0; i < count; i++) {
            jdbc.update("""
                    INSERT INTO financial_transactions
                        (id, owner_id, type, transaction_amount, description, category, occurred_at, created_at)
                    VALUES (?, ?, 'EXPENSE', 4.50, ?, 'TEST', ?, ?)
                    """, new UUID(owner.id().getMostSignificantBits(), i + 1), owner.id(), "item-" + i, time, time);
        }
    }

    private Account create(String role) throws Exception {
        var response = post("/admin/principals", ADMIN,
                "{\"username\":\"privacy-" + UUID.randomUUID() + "\",\"role\":\"" + role + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        return new Account(UUID.fromString(JsonPath.read(response.body(), "$.id")), JsonPath.read(response.body(), "$.token"));
    }

    private static List<?> rows(String body, String section) {
        return JsonPath.read(body, "$." + section);
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        return send(request("GET", path, token, null, null));
    }

    private HttpResponse<String> post(String path, String token, String body) throws Exception {
        return send(request("POST", path, token, body, null));
    }

    private CompletableFuture<HttpResponse<String>> async(String path, String token, String body) {
        return HTTP.sendAsync(request("POST", path, token, body, null), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, String token, String body, String snapshot) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api" + path))
                .timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (snapshot != null) request.header(PrivacyExportService.SNAPSHOT, snapshot);
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private record Account(UUID id, String token) {
        @Override public String toString() { return "Account[redacted]"; }
    }
}
