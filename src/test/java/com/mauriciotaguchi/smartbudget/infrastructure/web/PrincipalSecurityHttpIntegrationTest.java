package com.mauriciotaguchi.smartbudget.infrastructure.web;

import com.jayway.jsonpath.JsonPath;
import com.mauriciotaguchi.smartbudget.application.dto.FinancialSummary;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.h2.console.enabled=false",
        "app.security.enabled=false",
        "app.security.api-key=obsolete-shared-api-key",
        "management.endpoints.web.exposure.include=health,info"
})
class PrincipalSecurityHttpIntegrationTest {

    private static final String ADMIN_TOKEN = randomToken();
    private static final String DATABASE = "jdbc:h2:mem:security_" + UUID.randomUUID()
            + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE";
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> DATABASE);
        registry.add("app.security.bootstrap-admin-token", () -> ADMIN_TOKEN);
    }

    @Test
    void authenticationIsRequiredBeforeApiParsingAndOnlyHealthIsPublic() throws Exception {
        for (String path : List.of("/api/transactions", "/api/transactions/summary",
                "/api/audits", "/api/admin/principals", "/api/does-not-exist", "/actuator/info")) {
            assertStatus(request("GET", path, null, null), 401);
        }
        assertStatus(request("POST", "/api/assistant/text", null, "{}"), 401);
        assertStatus(request("POST", "/api/assistant/voice", null, "not-multipart"), 401);
        assertStatus(request("POST", "/api/transactions", null, "invalid-json"), 401);
        assertStatus(request("GET", "/actuator/health", null, null), 200);
        assertStatus(request("GET", "/actuator/info", ADMIN_TOKEN, null), 200);

        Principal user = newPrincipal("USER");
        assertStatus(request("GET", "/actuator/info", user.token(), null), 403);
    }

    @Test
    void obsoleteApiKeysCookiesQueryParametersAndMalformedTokensCannotAuthenticate() throws Exception {
        for (String authorization : List.of("Basic " + ADMIN_TOKEN, "Bearer short",
                "Bearer " + randomToken(), "Bearer " + ADMIN_TOKEN + "x", "Bearer " + "!".repeat(43))) {
            assertStatus(requestWithHeaders("GET", "/api/transactions", null,
                    Map.of("Authorization", authorization)), 401);
        }
        assertStatus(requestWithHeaders("GET", "/api/transactions", null,
                Map.of("X-API-Key", "obsolete-shared-api-key")), 401);
        assertStatus(requestWithHeaders("GET", "/api/transactions", null,
                Map.of("X-API-Key", ADMIN_TOKEN)), 401);
        assertStatus(requestWithHeaders("GET", "/api/transactions", null,
                Map.of("Cookie", "token=" + ADMIN_TOKEN + "; Authorization=Bearer%20" + ADMIN_TOKEN)), 401);
        assertStatus(request("GET", "/api/transactions?token=" + ADMIN_TOKEN
                + "&access_token=" + ADMIN_TOKEN, null, null), 401);
        assertStatus(request("GET", "/api/transactions", ADMIN_TOKEN, null), 200);
    }

    @Test
    void authenticationErrorsAreReadableAsUtf8Json() throws Exception {
        var missing = request("GET", "/api/transactions", null, null);
        var invalid = request("GET", "/api/transactions", "invalid", null);
        assertStatus(missing, 401);
        assertStatus(invalid, 401);
        assertThat(string(missing, "$.error")).isEqualTo("Autenticação necessária.");
        assertThat(string(invalid, "$.error")).isEqualTo("Credencial ausente ou inválida.");
    }

    @Test
    void purchaseFieldsRequireTheirDeclaredJsonTypes() throws Exception {
        Principal user = newPrincipal("USER");
        String transaction = """
                {"type":"EXPENSE","description":%s,"category":%s,"amount":%s}
                """;
        String path = "/api/transactions";
        for (String scalar : List.of("123", "12.5", "true")) {
            assertStatus(request("POST", path, user.token(), transaction.formatted(scalar, "\"TEST\"", 10)), 400);
            assertStatus(request("POST", path, user.token(), transaction.formatted("\"test\"", scalar, 10)), 400);
            assertStatus(request("POST", "/api/assistant/text", user.token(), "{\"message\":" + scalar + "}"), 400);
        }
        for (String amount : List.of("\"10\"", "\"10.25\"", "true")) {
            assertStatus(request("POST", path, user.token(), transaction.formatted("\"test\"", "\"TEST\"", amount)), 400);
        }
        assertThat(array(request("GET", path, user.token(), null))).isEmpty();
        assertThat(array(request("GET", "/api/audits", user.token(), null))).isEmpty();
        createTransaction(user.token(), "EXPENSE", "10", "test");
        createTransaction(user.token(), "EXPENSE", "10.25", "test");
        assertThat(array(request("GET", path, user.token(), null))).hasSize(2);
    }

    @Test
    void usernamesMustBeJsonStrings() throws Exception {
        String count = "SELECT COUNT(*) FROM auth_principals";
        long before = jdbc.queryForObject(count, Long.class);
        for (String scalar : List.of("123", "12.5", "true")) {
            String body = """
                    {"username":%s,"role":"USER"}
                    """.formatted(scalar);
            // A regression would put a freshly issued credential in the response body.
            assertThat(request("POST", "/api/admin/principals", ADMIN_TOKEN, body).statusCode()).isEqualTo(400);
        }
        assertThat(jdbc.queryForObject(count, Long.class)).isEqualTo(before);
    }

    @Test
    void jsonRequestsCannotSupplyOwnershipOrChangeIdentity() throws Exception {
        Principal user = newPrincipal("USER");
        Principal other = newPrincipal("USER");
        String transaction = """
                {"type":"EXPENSE","amount":19.75,"description":"test","category":"TEST","ownerId":"%s"}
                """.formatted(other.id());
        String command = """
                {"message":"Qual meu saldo?","owner_id":"%s"}
                """.formatted(other.id());

        assertStatus(request("POST", "/api/transactions", user.token(), transaction), 400);
        assertStatus(request("POST", "/api/assistant/text", user.token(), command), 400);
        for (Principal account : List.of(user, other)) {
            assertThat(array(request("GET", "/api/transactions", account.token(), null))).isEmpty();
            assertThat(array(request("GET", "/api/audits", account.token(), null))).isEmpty();
        }
    }

    @Test
    void reactivationRestoresOnlyTheOriginalOwnersDataAndRequiresANewCredential() throws Exception {
        Principal user = newPrincipal("USER");
        Principal other = newPrincipal("USER");
        String id = createTransaction(user.token(), "INCOME", "12.00", "user");
        String otherId = createTransaction(other.token(), "INCOME", "8.50", "other");
        String adminPath = "/api/admin/principals/" + user.id();
        assertStatus(request("POST", adminPath + "/revoke", ADMIN_TOKEN, null), 204);

        HttpResponse<String> reactivated = request("POST", adminPath + "/rotate-token", ADMIN_TOKEN, null);
        assertStatus(reactivated, 200);
        assertNoStore(reactivated);
        assertThat(string(reactivated, "$.id")).isEqualTo(user.id());
        assertStatus(request("GET", "/api/transactions", user.token(), null), 401);
        HttpResponse<String> rows = request("GET", "/api/transactions", string(reactivated, "$.token"), null);
        assertStatus(rows, 200);
        assertThat(array(rows)).hasSize(1);
        assertThat(rows.body()).contains(id).doesNotContain(otherId);
    }

    @Test
    void usersAndAdministratorsSeeOnlyTheirOwnFinancialDataAndCannotDeleteForeignRows() throws Exception {
        Principal alice = newPrincipal("USER");
        Principal bob = newPrincipal("USER");
        Principal administrator = newPrincipal("ADMIN");
        String aliceMarker = "alice-private-" + UUID.randomUUID();
        String bobMarker = "bob-private-" + UUID.randomUUID();
        String adminMarker = "admin-private-" + UUID.randomUUID();
        String aliceTransaction = createTransaction(alice.token(), "INCOME", "101.25", aliceMarker);
        String bobTransaction = createTransaction(bob.token(), "EXPENSE", "31.50", bobMarker);
        createTransaction(administrator.token(), "EXPENSE", "2.00", adminMarker);

        HttpResponse<String> aliceList = request("GET", "/api/transactions", alice.token(), null);
        HttpResponse<String> bobList = request("GET", "/api/transactions", bob.token(), null);
        HttpResponse<String> adminList = request("GET", "/api/transactions", administrator.token(), null);
        assertStatus(aliceList, 200);
        assertStatus(bobList, 200);
        assertStatus(adminList, 200);
        assertThat(aliceList.body()).contains(aliceMarker).doesNotContain(bobMarker, adminMarker);
        assertThat(bobList.body()).contains(bobMarker).doesNotContain(aliceMarker, adminMarker);
        assertThat(adminList.body()).contains(adminMarker).doesNotContain(aliceMarker, bobMarker);
        assertThat(array(aliceList)).hasSize(1);
        assertThat(array(bobList)).hasSize(1);
        assertThat(array(adminList)).hasSize(1);

        HttpResponse<String> aliceSummary = request("GET", "/api/transactions/summary", alice.token(), null);
        HttpResponse<String> bobSummary = request("GET", "/api/transactions/summary", bob.token(), null);
        assertStatus(aliceSummary, 200);
        assertStatus(bobSummary, 200);
        assertThat(number(aliceSummary, "$.totalIncome").doubleValue()).isEqualTo(101.25);
        assertThat(number(aliceSummary, "$.totalExpense").doubleValue()).isZero();
        assertThat(number(aliceSummary, "$.transactionCount").intValue()).isEqualTo(1);
        assertThat(number(bobSummary, "$.totalIncome").doubleValue()).isZero();
        assertThat(number(bobSummary, "$.totalExpense").doubleValue()).isEqualTo(31.50);

        assertStatus(request("DELETE", "/api/transactions/" + aliceTransaction, bob.token(), null), 404);
        assertStatus(request("DELETE", "/api/transactions/" + aliceTransaction, administrator.token(), null), 404);
        assertStatus(request("DELETE", "/api/transactions/" + UUID.randomUUID(), bob.token(), null), 404);
        assertThat(request("GET", "/api/transactions", alice.token(), null).body()).contains(aliceTransaction);
        assertStatus(request("DELETE", "/api/transactions/" + bobTransaction, bob.token(), null), 204);
        assertThat(array(request("GET", "/api/transactions", bob.token(), null))).isEmpty();
    }

    @Test
    void statementIsStableAcrossTiesAndPagesAndSummaryIncludesEveryOwnedCent() throws Exception {
        Principal owner = newPrincipal("USER");
        Principal other = newPrincipal("USER");
        String path = "/api/transactions";
        String sql = """
                INSERT INTO financial_transactions
                    (id, owner_id, type, transaction_amount, description, category, occurred_at, created_at)
                VALUES (?, ?, ?, ?, ?, 'TEST', ?, CURRENT_TIMESTAMP)
                """;
        LocalDateTime time = LocalDateTime.of(2026, 4, 3, 12, 30);
        long prefix = UUID.randomUUID().getMostSignificantBits();
        for (int i = 1; i <= 101; i++) {
            boolean income = i <= 2;
            jdbc.update(sql, new UUID(prefix, i), UUID.fromString(owner.id()), income ? "INCOME" : "EXPENSE",
                    new BigDecimal(income ? "99999999999999999.99" : "0.01"), "item-" + i,
                    i == 1 ? time.plusSeconds(1) : time);
        }
        jdbc.update(sql, UUID.randomUUID(), UUID.fromString(other.id()), "INCOME", BigDecimal.TEN,
                "other-owner", time.plusDays(1));
        jdbc.update(sql, UUID.randomUUID(), null, "INCOME", BigDecimal.TEN,
                "unassigned", time.plusDays(1));

        var first = request("GET", path, owner.token(), null);
        var second = request("GET", path + "?page=1&ownerId=" + other.id(), owner.token(), null);
        var last = request("GET", path + "?page=2&size=50", owner.token(), null);
        assertPage(first, 0, 50, true, 50);
        assertPage(second, 1, 50, true, 50);
        assertPage(last, 2, 50, false, 1);
        var descriptions = new ArrayList<String>();
        for (var response : List.of(first, second, last)) {
            descriptions.addAll(JsonPath.<List<String>>read(response.body(), "$[*].description"));
        }
        assertThat(descriptions.get(0)).isEqualTo("item-1");
        for (int i = 1; i < 101; i++) {
            assertThat(descriptions.get(i)).isEqualTo("item-" + (102 - i));
        }
        assertPage(request("GET", path + "?page=3", owner.token(), null), 3, 50, false, 0);
        assertPage(request("GET", path + "?size=100", owner.token(), null), 0, 100, true, 100);
        var single = request("GET", path + "?size=1&ownerId=" + owner.id(), other.token(), null);
        assertPage(single, 0, 1, false, 1);
        assertThat(string(single, "$[0].description")).isEqualTo("other-owner");

        var response = request("GET", path + "/summary?ownerId=" + other.id(), owner.token(), null);
        assertStatus(response, 200);
        var summary = JsonMapper.builder().build().readValue(response.body(), FinancialSummary.class);
        assertThat(summary.transactionCount()).isEqualTo(101L);
        assertThat(summary.totalIncome()).isEqualByComparingTo("199999999999999999.98");
        assertThat(summary.totalExpense()).isEqualByComparingTo("0.99");
        assertThat(summary.balance()).isEqualByComparingTo("199999999999999998.99");

        var text = request("POST", "/api/assistant/text", owner.token(), "{\"message\":\"Mostre o extrato\"}");
        assertStatus(text, 200);
        assertThat(string(text, "$.answer")).contains("(item-1)", "(item-53)", "/api/transactions?page=1&size=50")
                .doesNotContain("(item-52)", "(item-2)", "unassigned", "other-owner");
    }

    @Test
    void emptyStatementAndInvalidOrAmbiguousPageParametersHaveExplicitResponses() throws Exception {
        Principal owner = newPrincipal("USER");
        String path = "/api/transactions";
        assertPage(request("GET", path, owner.token(), null), 0, 50, false, 0);
        assertPage(request("GET", path + "?page=2147483647&size=1", owner.token(), null),
                Integer.MAX_VALUE, 1, false, 0);
        for (String invalid : List.of("size=0", "size=101", "size=-1", "page=-1", "page=0.5",
                "page=x", "size=abc", "size=", "page=", "page=0&page=1", "size=1&size=1",
                "page=2147483648", "size=2147483648", "page=2147483647&size=2")) {
            assertStatus(request("GET", path + "?" + invalid, owner.token(), null), 400);
        }
        var response = request("GET", path + "/summary", owner.token(), null);
        assertStatus(response, 200);
        var summary = JsonMapper.builder().build().readValue(response.body(), FinancialSummary.class);
        assertThat(summary.transactionCount()).isZero();
        assertThat(summary.totalIncome()).isZero();
        assertThat(summary.totalExpense()).isZero();
        assertThat(summary.balance()).isZero();
    }

    @Test
    void recentExpensesAreFilteredBeforePagingAndNavigationKeepsTheOwnerAndType() throws Exception {
        Principal owner = newPrincipal("USER");
        Principal other = newPrincipal("USER");
        LocalDateTime start = LocalDateTime.of(2025, 2, 1, 0, 0);
        insertEntry(owner, "EXPENSE", "8.45", "primeira-despesa", start);
        for (int i = 1; i <= 51; i++) {
            insertEntry(owner, "INCOME", "99.00", "receita-" + i, start.plusDays(i));
        }
        insertEntry(other, "EXPENSE", "404.00", "outra-conta", start.plusDays(52));
        insertEntry(null, "EXPENSE", "410.00", "sem-titular", start.plusDays(53));

        for (String question : List.of("Últimos gastos", "Gastos recentes", "Quais são os meus últimos gastos?")) {
            assertThat(answer(owner, question)).contains("primeira-despesa", "8.45")
                    .doesNotContain("receita-", "outra-conta", "sem-titular", "página 2");
        }

        for (int i = 1; i <= 50; i++) {
            insertEntry(owner, "EXPENSE", "0.01", "despesa-" + i, start.plusHours(i));
        }
        assertThat(answer(owner, "Últimas despesas")).contains("despesa-50", "Gastos recentes página 2")
                .doesNotContain("primeira-despesa", "receita-", "outra-conta", "sem-titular", "/api/transactions");
        assertThat(answer(owner, "Gastos recentes página 2")).contains("primeira-despesa")
                .doesNotContain("despesa-50", "receita-", "outra-conta", "sem-titular", "página 3");
        assertThat(answer(owner, "Gastos recentes página 3")).contains("Nenhuma despesa");
        assertThat(answer(other, "Gastos recentes")).contains("outra-conta").doesNotContain("primeira-despesa");
    }

    @Test
    void datedSpendingIncludesOnlyOwnerExpensesInTheRequestedUtcCalendarPeriod() throws Exception {
        Principal owner = newPrincipal("USER");
        Principal other = newPrincipal("USER");
        LocalDateTime first = LocalDateTime.of(2024, 2, 1, 0, 0);
        LocalDateTime next = first.plusMonths(1);
        insertEntry(owner, "EXPENSE", "16.00", "antes", first.minusNanos(1_000));
        insertEntry(owner, "EXPENSE", "1.11", "inicio", first);
        insertEntry(owner, "EXPENSE", "2.22", "ultimo", next.minusNanos(1_000));
        insertEntry(owner, "EXPENSE", "32.00", "depois", next);
        insertEntry(owner, "INCOME", "128.00", "entrada", first);
        insertEntry(other, "EXPENSE", "64.00", "outra-conta", first);
        insertEntry(null, "EXPENSE", "256.00", "sem-titular", first);

        assertThat(answer(owner, "Quanto gastei em 02/2024?")).contains("01/02/2024 a 29/02/2024", "UTC", "R$ 3.33");
        assertThat(answer(owner, "Quanto gastei em 2024-02-29?")).contains("R$ 2.22");
        assertThat(answer(owner, "Quanto gastei em 01/03/2024?")).contains("R$ 32.00");
        assertThat(answer(owner, "Quanto gastei em 02/03/2024?")).contains("R$ 0.00");
        assertThat(answer(other, "Quanto gastei em 2024-02?")).contains("R$ 64.00");
        assertThat(answer(owner, "Quanto gastei?")).contains("todo o histórico", "R$ 51.33");
        assertThat(answer(owner, "Quanto gastei esta semana?")).contains("filtro ou período").doesNotContain("R$");
        var response = request("GET", "/api/transactions/summary", owner.token(), null);
        assertStatus(response, 200);
        var summary = JsonMapper.builder().build().readValue(response.body(), FinancialSummary.class);
        assertThat(summary.transactionCount()).isEqualTo(5L);
        assertThat(summary.totalIncome()).isEqualByComparingTo("128.00");
        assertThat(summary.totalExpense()).isEqualByComparingTo("51.33");
    }

    private void insertEntry(Principal owner, String type, String amount, String description, LocalDateTime occurredAt) {
        jdbc.update("""
                INSERT INTO financial_transactions
                  (id, owner_id, type, transaction_amount, description, category, occurred_at, created_at)
                VALUES (?, ?, ?, ?, ?, 'TEST', ?, CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), owner == null ? null : UUID.fromString(owner.id()), type,
                new BigDecimal(amount), description, occurredAt);
    }

    private String answer(Principal owner, String message) throws Exception {
        var response = request("POST", "/api/assistant/text", owner.token(),
                JsonMapper.builder().build().writeValueAsString(Map.of("message", message)));
        assertStatus(response, 200);
        return string(response, "$.answer");
    }

    private static void assertPage(HttpResponse<String> response, int page, int size, boolean hasNext, int rows) {
        assertStatus(response, 200);
        assertThat(response.headers().firstValue("X-Page")).contains(Integer.toString(page));
        assertThat(response.headers().firstValue("X-Page-Size")).contains(Integer.toString(size));
        assertThat(response.headers().firstValue("X-Has-Next")).contains(Boolean.toString(hasNext));
        assertThat(array(response)).hasSize(rows);
    }

    @Test
    void previewAndAmbiguousAmountsLeaveTheBalanceUntouched() throws Exception {
        String token = newPrincipal("USER").token();
        String assistant = "/api/assistant/text";
        for (String command : List.of("Despesa de 89,90", "Não confirmar despesa de 89,90",
                "Confirmar despesa de 89,90?")) {
            HttpResponse<String> preview = request("POST", assistant, token, "{\"message\":\"" + command + "\"}");
            assertStatus(preview, 200);
            assertThat(string(preview, "$.answer")).contains("Confirme antes de salvar");
        }
        assertStatus(request("POST", assistant, token, "{\"message\":\"Confirmar despesa de 12,34 ou 20\"}"), 400);
        assertThat(array(request("GET", "/api/transactions", token, null))).isEmpty();

        assertStatus(request("POST", assistant, token, "{\"message\":\"Confirmar receita de 1.200,50\"}"), 200);
        assertStatus(request("POST", assistant, token, "{\"message\":\"Confirmar despesa de 89.90\"}"), 200);
        HttpResponse<String> summary = request("GET", "/api/transactions/summary", token, null);
        assertStatus(summary, 200);
        assertThat(number(summary, "$.transactionCount").intValue()).isEqualTo(2);
        assertThat(number(summary, "$.balance").doubleValue()).isEqualTo(1110.60);
    }

    @Test
    void assistantTransactionsAndAuditHistoryRemainScopedToTheAuthenticatedPrincipal() throws Exception {
        Principal alice = newPrincipal("USER");
        Principal bob = newPrincipal("USER");
        Principal administrator = newPrincipal("ADMIN");
        String aliceMarker = "privatealice" + UUID.randomUUID();
        String bobMarker = "privatebob" + UUID.randomUUID();
        String aliceCommand = "CONFIRMAR despesa de 27,49 na categoria " + aliceMarker;

        assertStatus(request("POST", "/api/assistant/text", alice.token(),
                "{\"message\":\"" + aliceCommand + "\"}"), 200);
        assertStatus(request("POST", "/api/assistant/text", bob.token(),
                "{\"message\":\"Qual meu saldo? " + bobMarker + "\"}"), 200);

        HttpResponse<String> aliceAudits = request("GET", "/api/audits", alice.token(), null);
        HttpResponse<String> bobAudits = request("GET", "/api/audits", bob.token(), null);
        HttpResponse<String> adminAudits = request("GET", "/api/audits", administrator.token(), null);
        assertStatus(aliceAudits, 200);
        assertStatus(bobAudits, 200);
        assertStatus(adminAudits, 200);
        assertOwnMetadata(aliceAudits, alice, aliceMarker, bobMarker);
        assertOwnMetadata(bobAudits, bob, aliceMarker, bobMarker);
        assertThat(array(adminAudits)).isEmpty();

        HttpResponse<String> aliceTransactions = request("GET", "/api/transactions", alice.token(), null);
        assertStatus(aliceTransactions, 200);
        assertThat(array(aliceTransactions)).hasSize(1);
        assertThat(number(request("GET", "/api/transactions/summary", alice.token(), null),
                "$.totalExpense").doubleValue()).isEqualTo(27.49);
        assertThat(array(request("GET", "/api/transactions", bob.token(), null))).isEmpty();

        HttpResponse<String> bobAssistant = request("POST", "/api/assistant/text", bob.token(),
                "{\"message\":\"Liste minhas transações\"}");
        assertStatus(bobAssistant, 200);
        assertThat(bobAssistant.body()).doesNotContain(aliceMarker, "27.49");
    }

    @Test
    void ordinalRolesCannotCreateAccounts() throws Exception {
        for (String role : List.of("0", "1", "\"0\"", "\"1\"")) {
            String username = "test-" + UUID.randomUUID();
            assertStatus(request("POST", "/api/admin/principals", ADMIN_TOKEN,
                    "{\"username\":\"" + username + "\",\"role\":" + role + "}"), 400);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auth_principals WHERE username = ?",
                    Integer.class, username)).isZero();
        }
    }

    @Test
    void ordinaryUsersCannotCreateListRotateOrRevokePrincipals() throws Exception {
        Principal user = newPrincipal("USER");
        Principal other = newPrincipal("USER");
        assertStatus(request("GET", "/api/admin/principals", user.token(), null), 403);
        assertStatus(request("POST", "/api/admin/principals", user.token(),
                "{\"username\":\"attempted-escalation\",\"role\":\"ADMIN\"}"), 403);
        assertStatus(request("POST", "/api/admin/principals/" + other.id() + "/rotate-token",
                user.token(), null), 403);
        assertStatus(request("POST", "/api/admin/principals/" + other.id() + "/revoke",
                user.token(), null), 403);
        assertStatus(request("GET", "/api/transactions", other.token(), null), 200);
    }

    @Test
    void tokenRotationInvalidatesOldCredentialAndRevocationInvalidatesTheNewOne() throws Exception {
        Principal user = newPrincipal("USER");
        String marker = "retained-after-rotation-" + UUID.randomUUID();
        createTransaction(user.token(), "INCOME", "15.00", marker);

        HttpResponse<String> rotated = request("POST", "/api/admin/principals/" + user.id()
                + "/rotate-token", ADMIN_TOKEN, null);
        assertStatus(rotated, 200);
        assertNoStore(rotated);
        String newToken = string(rotated, "$.token");
        assertThat(newToken).matches("[A-Za-z0-9_-]{43}").isNotEqualTo(user.token());
        assertThat(string(rotated, "$.id")).isEqualTo(user.id());
        assertStatus(request("GET", "/api/transactions", user.token(), null), 401);
        HttpResponse<String> retained = request("GET", "/api/transactions", newToken, null);
        assertStatus(retained, 200);
        assertThat(retained.body()).contains(marker);

        HttpResponse<String> revoked = request("POST", "/api/admin/principals/" + user.id()
                + "/revoke", ADMIN_TOKEN, null);
        assertThat(revoked.statusCode()).isBetween(200, 299);
        assertStatus(request("GET", "/api/transactions", newToken, null), 401);
        assertStatus(request("GET", "/api/audits", newToken, null), 401);
        assertStatus(request("POST", "/api/assistant/text", newToken,
                "{\"message\":\"Qual meu saldo?\"}"), 401);
    }

    @Test
    void principalListingsNeverExposeCredentialsAndAdministratorsCannotRevokeThemselves() throws Exception {
        Principal user = newPrincipal("USER");
        Principal administrator = newPrincipal("ADMIN");
        HttpResponse<String> listed = request("GET", "/api/admin/principals", ADMIN_TOKEN, null);
        assertStatus(listed, 200);
        assertThat(array(listed)).isNotEmpty();
        assertThat(listed.body()).contains(user.username(), administrator.username())
                .doesNotContain(user.token(), administrator.token(), ADMIN_TOKEN,
                        "\"token\"", "tokenHash", "token_hash", "password", "secret");

        HttpResponse<String> selfRevoke = request("POST", "/api/admin/principals/" + administrator.id()
                + "/revoke", administrator.token(), null);
        assertThat(selfRevoke.statusCode()).isBetween(400, 499);
        assertStatus(request("GET", "/api/admin/principals", administrator.token(), null), 200);
    }

    @Test
    void legacyRowsWithoutOwnersRemainQuarantinedForUsersAndAdministrators() throws Exception {
        Principal user = newPrincipal("USER");
        Principal administrator = newPrincipal("ADMIN");
        UUID legacyId = UUID.randomUUID();
        String marker = "legacy-unassigned-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO financial_transactions
                    (id, type, transaction_amount, description, category, occurred_at, created_at)
                VALUES (?, 'INCOME', 9999.00, ?, 'LEGACY', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, legacyId, marker);
        jdbc.update("""
                INSERT INTO ai_interactions_legacy
                    (channel, mode, input_text, response_text, status, created_at)
                VALUES ('TEXT', 'demo', ?, ?, 'SUCCESS', CURRENT_TIMESTAMP)
                """, marker, marker);

        for (String token : List.of(user.token(), administrator.token(), ADMIN_TOKEN)) {
            HttpResponse<String> transactions = request("GET", "/api/transactions", token, null);
            HttpResponse<String> audits = request("GET", "/api/audits", token, null);
            assertStatus(transactions, 200);
            assertStatus(audits, 200);
            assertThat(transactions.body()).doesNotContain(marker, legacyId.toString());
            assertThat(audits.body()).doesNotContain(marker);
            HttpResponse<String> summary = request("GET", "/api/transactions/summary", token, null);
            assertStatus(summary, 200);
            assertThat(number(summary, "$.transactionCount").intValue()).isZero();
            assertStatus(request("DELETE", "/api/transactions/" + legacyId, token, null), 404);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM financial_transactions WHERE id = ?",
                Integer.class, legacyId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_interactions_legacy WHERE input_text = ?",
                Integer.class, marker)).isEqualTo(1);
    }

    @Test
    void exportIsPagedOwnerOnlyAndNeverReplaysSecretsOrLegacyContent() throws Exception {
        Principal user = newPrincipal("USER");
        Principal other = newPrincipal("USER");
        Principal admin = newPrincipal("ADMIN");
        String key = "export-" + UUID.randomUUID();
        var saved = requestWithHeaders("POST", "/api/transactions", """
                {"type":"INCOME","amount":20.10,"description":"titular","category":"TEST"}
                """, Map.of("Authorization", "Bearer " + user.token(), "Idempotency-Key", key));
        assertStatus(saved, 201);
        String transaction = string(saved, "$.id");
        String foreign = createTransaction(other.token(), "INCOME", "50.00", "foreign-record");
        String legacy = "legacy-content-" + UUID.randomUUID();
        UUID owner = UUID.fromString(user.id());
        jdbc.update("""
                INSERT INTO ai_interactions_legacy (owner_id, channel, mode, input_text, status, created_at)
                VALUES (?, 'TEXT', 'demo', ?, 'SUCCESS', CURRENT_TIMESTAMP)
                """, owner, legacy);
        for (int i = 0; i < 101; i++) {
            jdbc.update("""
                    INSERT INTO ai_interactions (owner_id, channel, mode, status, created_at)
                    VALUES (?, 'TEXT', 'demo', 'SUCCESS', CURRENT_TIMESTAMP)
                    """, owner);
        }
        var hashes = jdbc.queryForMap("""
                SELECT token_hash, key_hash, request_hash FROM auth_principals a
                    JOIN financial_idempotency i ON i.owner_id = a.id WHERE a.id = ?
                """, owner);
        String path = "/api/me/export";
        assertStatus(request("GET", path, null, null), 401);
        assertStatus(request("GET", path + "?page=-1", user.token(), null), 400);
        var first = request("GET", path + "?ownerId=" + other.id(), user.token(), null);
        assertStatus(first, 200);
        assertNoStore(first);
        assertThat(first.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
        assertThat(first.body()).contains(user.id(), transaction, user.username())
                .doesNotContain(user.token(), key, foreign, other.username(), "foreign-record", legacy);
        hashes.values().forEach(value -> assertThat(first.body()).doesNotContain(value.toString()));
        assertThat(string(first, "$.transactions[0].amount")).isEqualTo("20.10");
        assertThat(string(first, "$.operations[0].resourceId")).isEqualTo(transaction);
        assertThat(number(first, "$.audits.length()").intValue()).isEqualTo(100);
        assertThat((boolean) JsonPath.read(first.body(), "$.hasNext")).isTrue();
        var second = requestWithHeaders("GET", path + "?page=1", null, Map.of(
                "Authorization", "Bearer " + user.token(),
                "X-Export-Snapshot", first.headers().firstValue("X-Export-Snapshot").orElseThrow()));
        assertStatus(second, 200);
        assertThat(number(second, "$.audits.length()").intValue()).isEqualTo(1);
        assertThat(number(second, "$.audits[0].id").longValue())
                .isGreaterThan(number(first, "$.audits[99].id").longValue());
        assertThat((boolean) JsonPath.read(second.body(), "$.hasNext")).isFalse();
        assertThat(second.body()).doesNotContain(transaction, foreign);
        for (Principal outsider : List.of(admin, other)) {
            var scoped = request("GET", path + "?ownerId=" + user.id(), outsider.token(), null);
            assertStatus(scoped, 200);
            assertThat(scoped.body()).doesNotContain(transaction, user.id(), legacy);
            assertThat(number(scoped, "$.audits.length()").intValue()).isZero();
            assertThat(number(scoped, "$.operations.length()").intValue()).isZero();
        }
    }

    @Test
    void erasureRequestsAreConfirmedIdempotentAndWithdrawableOnlyByTheirOwnerBeforeReview() throws Exception {
        Principal user = newPrincipal("USER");
        Principal admin = newPrincipal("ADMIN");
        Principal other = newPrincipal("USER");
        String transaction = createTransaction(user.token(), "EXPENSE", "15.45", "keep-until-review");
        String path = "/api/me/erasure-requests";
        String confirmation = "{\"confirmation\":\"REQUEST_ERASURE\"}";
        assertStatus(request("GET", path, null, null), 401);
        assertStatus(request("POST", path, null, confirmation), 401);
        assertStatus(request("POST", path, user.token(), "{}"), 400);
        for (String body : List.of("{\"confirmation\":\"NO\",\"confirmation\":\"REQUEST_ERASURE\"}",
                "{\"confirmation\":\"REQUEST_ERASURE\",\"confirmation\":\"NO\"}")) {
            assertStatus(request("POST", path, user.token(), body), 400);
        }
        assertStatus(request("POST", path, user.token(),
                "{\"confirmation\":\"REQUEST_ERASURE\",\"ownerId\":\"" + other.id() + "\"}"), 400);
        assertThat(array(request("GET", path, user.token(), null))).isEmpty();

        var pending = request("POST", path, user.token(), confirmation);
        assertStatus(pending, 202);
        assertNoStore(pending);
        String id = string(pending, "$.requestId");
        assertThat(string(pending, "$.status")).isEqualTo("PENDING");
        var retry = request("POST", path, user.token(), confirmation);
        assertStatus(retry, 202);
        assertThat(retry.body()).isEqualTo(pending.body());
        assertThat(request("GET", "/api/me/export", user.token(), null).body()).contains(id, transaction);
        for (Principal outsider : List.of(admin, other)) {
            assertThat(array(request("GET", path + "?ownerId=" + user.id(), outsider.token(), null))).isEmpty();
            assertStatus(request("DELETE", path + "/" + id, outsider.token(), null), 404);
        }
        assertStatus(request("DELETE", path + "/" + id, user.token(), null), 204);
        assertThat(array(request("GET", path, user.token(), null))).isEmpty();
        var next = request("POST", path, user.token(), confirmation);
        String newId = string(next, "$.requestId");
        assertThat(newId).isNotEqualTo(id);
        jdbc.update("UPDATE privacy_erasure_requests SET status = 'IN_REVIEW' WHERE request_id = ?",
                UUID.fromString(newId));
        assertStatus(request("DELETE", path + "/" + newId, user.token(), null), 404);
        var current = request("GET", path, user.token(), null);
        assertStatus(current, 200);
        assertNoStore(current);
        assertThat(string(current, "$[0].status")).isEqualTo("IN_REVIEW");
        assertThat(request("GET", "/api/transactions", user.token(), null).body()).contains(transaction);
        assertStatus(request("POST", "/api/admin/principals/" + user.id() + "/revoke", ADMIN_TOKEN, null), 204);
        assertStatus(request("GET", "/api/me/export", user.token(), null), 401);
        assertStatus(request("GET", path, user.token(), null), 401);
    }

    @Test
    void failureAuditAndServerCorrelationNeverEchoInputOrClientHeader() throws Exception {
        Principal owner = newPrincipal("USER");
        String marker = "private-" + UUID.randomUUID();
        var response = requestWithHeaders("POST", "/api/assistant/text",
                "{\"message\":\"Confirmar despesa de 12,34 ou 20\"}",
                Map.of("Authorization", "Bearer " + owner.token(), "X-Request-ID", marker));
        assertStatus(response, 400);
        UUID generated = UUID.fromString(response.headers().firstValue("X-Request-ID").orElseThrow());
        assertThat(generated.version()).isEqualTo(4);
        var audit = request("GET", "/api/audits", owner.token(), null);
        assertThat(array(audit)).hasSize(1);
        assertThat(string(audit, "$[0].status")).isEqualTo("ERROR");
        assertThat(audit.body()).doesNotContain(marker, "12,34", "input", "response", "error", "exception");
    }

    @Test
    void retentionRequiresAdminConfirmationAndAnExplicitPolicy() throws Exception {
        Principal owner = newPrincipal("USER");
        String path = "/api/admin/privacy/purge-audits";
        String confirmation = "{\"confirmation\":\"PURGE_EXPIRED_AUDITS\"}";
        assertStatus(request("POST", path, null, confirmation), 401);
        assertStatus(request("POST", path, owner.token(), confirmation), 403);
        assertStatus(request("POST", path, ADMIN_TOKEN, "{}"), 400);
        assertStatus(request("POST", path, ADMIN_TOKEN, confirmation), 409);
    }

    private void assertOwnMetadata(HttpResponse<String> response, Principal owner, String... markers) {
        assertThat(array(response)).hasSize(1);
        assertThat(number(response, "$[0].id").longValue()).isEqualTo(jdbc.queryForObject(
                "SELECT id FROM ai_interactions WHERE owner_id = ?", Long.class, UUID.fromString(owner.id())));
        assertThat(response.body()).doesNotContain(markers)
                .doesNotContain("input", "response", "error", "ownerId", "transcript");
        assertThat(string(response, "$[0].status")).isEqualTo("SUCCESS");
        assertThat(string(response, "$[0].channel")).isEqualTo("TEXT");
    }

    private Principal newPrincipal(String role) throws Exception {
        String username = "test-" + UUID.randomUUID();
        HttpResponse<String> response = request("POST", "/api/admin/principals", ADMIN_TOKEN,
                "{\"username\":\"" + username + "\",\"role\":\"" + role + "\"}");
        assertStatus(response, 201);
        assertNoStore(response);
        String token = string(response, "$.token");
        assertThat(token).matches("[A-Za-z0-9_-]{43}");
        assertThat((Boolean) JsonPath.read(response.body(), "$.active")).isTrue();
        assertThat(string(response, "$.role")).isEqualTo(role);
        return new Principal(string(response, "$.id"), username, token);
    }

    private String createTransaction(String token, String type, String amount, String description) throws Exception {
        HttpResponse<String> response = request("POST", "/api/transactions", token,
                "{\"type\":\"" + type + "\",\"amount\":" + amount + ",\"description\":\""
                        + description + "\",\"category\":\"TEST\"}");
        assertStatus(response, 201);
        return string(response, "$.id");
    }

    private HttpResponse<String> request(String method, String path, String token, String body) throws Exception {
        return requestWithHeaders(method, path, body,
                token == null ? Map.of() : Map.of("Authorization", "Bearer " + token));
    }

    private HttpResponse<String> requestWithHeaders(String method, String path, String body,
                                                   Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json");
        headers.forEach(builder::header);
        return CLIENT.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as("HTTP status for %s: %s", response.uri(), response.body())
                .isEqualTo(status);
    }

    private static void assertNoStore(HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
    }

    private static List<?> array(HttpResponse<String> response) {
        return JsonPath.read(response.body(), "$");
    }

    private static String string(HttpResponse<String> response, String path) {
        return JsonPath.read(response.body(), path);
    }

    private static Number number(HttpResponse<String> response, String path) {
        return JsonPath.read(response.body(), path);
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private record Principal(String id, String username, String token) {
    }
}
