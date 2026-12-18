package com.mauriciotaguchi.smartbudget.infrastructure.idempotency;

import com.jayway.jsonpath.JsonPath;
import com.mauriciotaguchi.smartbudget.application.dto.CreateTransactionCommand;
import com.mauriciotaguchi.smartbudget.application.usecase.CreateTransactionUseCase;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import com.mauriciotaguchi.smartbudget.infrastructure.ai.*;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialIdempotency.Operation;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import com.mauriciotaguchi.smartbudget.infrastructure.security.OpaqueTokenService;
import com.mauriciotaguchi.smartbudget.infrastructure.security.PrincipalRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.audio.transcription.TranscriptionModel;
import org.springframework.ai.audio.tts.TextToSpeechModel;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class FinancialIdempotencyTest {
    private static final String ADMIN = new OpaqueTokenService().generate();
    private static final String DB = "jdbc:h2:mem:retries_" + UUID.randomUUID();
    private static final String CREATE = "/api/transactions";
    private static final String TEXT = "/api/assistant/text";
    private static final String EXPENSE = """
            {"type":"EXPENSE","amount":10.00,"description":"Coffee","category":"TEST"}
            """;
    private static final String CONFIRM = "Confirmar despesa de 10";
    private static final String REGISTRATION_PROMPT = "CONFIRMAR EXPENSE 10.00";
    private static final String DELETION_PROMPT = "CONFIRMAR EXCLUSÃO";
    private static final String MESSAGE = "{\"message\":\"" + CONFIRM + "\"}";
    private static final HttpClient CLIENT = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5)).build();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> DB);
        properties.add("app.security.bootstrap-admin-token", () -> ADMIN);
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private FinancialIdempotency idempotency;
    @Autowired private CreateTransactionUseCase create;
    @Autowired private FinancialToolsFactory factory;
    @Autowired private AiAuditService audit;
    @LocalServerPort private int port;
    private String token;
    private UUID owner;
    private final String key = UUID.randomUUID().toString();

    @BeforeEach
    void account() throws Exception {
        var response = send("POST", "/api/admin/principals", ADMIN, null,
                "{\"username\":\"test-" + UUID.randomUUID() + "\",\"role\":\"USER\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        token = JsonPath.read(response.body(), "$.token");
        owner = UUID.fromString(JsonPath.read(response.body(), "$.id"));
        authenticate(token);
    }

    private void authenticate(String bearer) {
        // The tests invoking bound callbacks directly use the same identity as the HTTP filter.
        var principal = new AuthenticatedPrincipal(owner, "test", PrincipalRole.USER,
                new OpaqueTokenService().hash(bearer));
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, List.of()));
        SecurityContextHolder.setContext(context);
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void bindingRequiresTheActualAuthenticatedOwner() {
        assertThatThrownBy(() -> idempotency.bind(UUID.randomUUID(), Operation.CREATE, key, "expense"))
                .isInstanceOf(AccessDeniedException.class);
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> idempotency.bind(owner, Operation.CREATE, null, "expense"))
                .isInstanceOf(AccessDeniedException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void revocationBeforeAsyncCallbackStopsCreationWithOrWithoutKey(boolean keyed) throws Exception {
        var write = idempotency.bind(owner, Operation.ASSISTANT_TEXT, keyed ? key : null, CONFIRM);
        var command = new CreateTransactionCommand(TransactionType.EXPENSE, BigDecimal.TEN, "Test", "TEST");
        // Simulate an external tool waiting for a response, then running on a worker thread.
        var resume = new CompletableFuture<Void>();
        var callback = resume.thenApplyAsync(ignored -> write.create(() -> create.execute(owner, command)));
        assertThat(send("POST", "/api/admin/principals/" + owner + "/revoke", ADMIN, null, null).statusCode())
                .isEqualTo(204);
        resume.complete(null);
        assertThatThrownBy(() -> callback.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(write::previousAnswer).isInstanceOf(AccessDeniedException.class);
        assertThat(count()).isZero();
        assertThat(receipts()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rotationBeforeTextCallbackStopsDeletionWithOrWithoutKey(boolean keyed) throws Exception {
        var created = send("POST", CREATE, token, null, EXPENSE);
        UUID id = UUID.fromString(JsonPath.read(created.body(), "$.id"));
        var write = idempotency.bind(owner, Operation.ASSISTANT_TEXT, keyed ? key : null, "Confirmar excluir " + id);
        var rotation = send("POST", "/api/admin/principals/" + owner + "/rotate-token", ADMIN, null, null);
        assertThat(rotation.statusCode()).isEqualTo(200);
        String newToken = JsonPath.read(rotation.body(), "$.token");
        authenticate(newToken);
        // Even a freshly authenticated caller cannot upgrade a previously bound operation.
        assertThatThrownBy(() -> write.delete(id, () -> jdbc.update(
                "DELETE FROM financial_transactions WHERE owner_id = ? AND id = ?", owner, id)))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(count()).isOne();
        assertThat(receipts()).isZero();
        assertThat(send("DELETE", CREATE + "/" + id, newToken, keyed ? key : null, null).statusCode()).isEqualTo(204);
        assertThat(count()).isZero();
    }

    @Test
    void receiptCoversTheFullDayAfterCreationAndReplayDoesNotExtendIt() {
        var write = idempotency.bind(owner, Operation.CREATE, key, "expense");
        var command = new CreateTransactionCommand(TransactionType.EXPENSE, BigDecimal.TEN, "Test", "TEST");
        var saved = write.create(() -> create.execute(owner, command));
        String expiry = "SELECT expires_at FROM financial_idempotency WHERE owner_id = ?";
        var expiresAt = jdbc.queryForObject(expiry, OffsetDateTime.class, owner);
        assertThat(expiresAt).isAfterOrEqualTo(saved.occurredAt().atOffset(ZoneOffset.UTC).plusHours(24));
        assertThat(expiresAt).isBeforeOrEqualTo(OffsetDateTime.now(ZoneOffset.UTC).plusHours(24));
        assertThat(write.create(() -> { throw new AssertionError("Replayed creation"); })).isEqualTo(saved);
        assertThat(jdbc.queryForObject(expiry, OffsetDateTime.class, owner)).isEqualTo(expiresAt);
    }

    @Test
    void concurrentPostsReturnTheSameResourceAndScopeTheKeyByOwnerAndOperation() throws Exception {
        List<HttpResponse<String>> responses = parallel(CREATE, EXPENSE);
        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(201);
        assertThat(responses).extracting(HttpResponse::body).containsOnly(responses.get(0).body());
        assertThat(send("POST", CREATE, token, key, EXPENSE.replace("10.00", "10")).body())
                .isEqualTo(responses.get(0).body());
        assertThat(send("POST", CREATE, token, key, EXPENSE.replace("Coffee", "Cafe")).statusCode()).isEqualTo(409);
        assertThat(count()).isOne();

        var other = send("POST", CREATE, ADMIN, key, EXPENSE);
        assertThat(other.statusCode()).isEqualTo(201);
        assertThat(other.body()).isNotEqualTo(responses.get(0).body());
        assertThat(send("POST", TEXT, token, key, MESSAGE).statusCode()).isEqualTo(200);
        assertThat(count()).isEqualTo(2);
    }

    @Test
    void simultaneousDifferentIntentsReturnOneConflictAndOneCommit() throws Exception {
        var a = CLIENT.sendAsync(request("POST", TEXT, token, key, MESSAGE), HttpResponse.BodyHandlers.ofString());
        var b = CLIENT.sendAsync(request("POST", TEXT, token, key, MESSAGE.replace("10", "11")),
                HttpResponse.BodyHandlers.ofString());
        CompletableFuture.allOf(a, b).get(25, TimeUnit.SECONDS);
        assertThat(List.of(a.join().statusCode(), b.join().statusCode())).containsExactlyInAnyOrder(200, 409);
        assertThat(count()).isOne();
        assertThat(receipts()).isOne();
    }

    @Test
    void concurrentConfirmationsWriteOnceAndDoNotPersistTheCommand() throws Exception {
        var responses = parallel(TEXT, MESSAGE);
        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(200);
        assertThat(count()).isOne();
        assertThat(audits("SUCCESS")).isOne();
        String id = jdbc.queryForObject("SELECT id FROM financial_transactions WHERE owner_id = ?", UUID.class, owner)
                .toString();
        assertThat(responses).allSatisfy(r -> assertThat(r.body()).contains(id));
        assertThat(send("POST", TEXT, token, key, MESSAGE.replace("10", "11")).statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT description FROM financial_transactions WHERE owner_id = ?",
                String.class, owner)).doesNotContain(CONFIRM);
        var row = jdbc.queryForMap("SELECT * FROM financial_idempotency WHERE owner_id = ?", owner);
        assertThat(row.toString()).doesNotContain(key, CONFIRM);
        assertThat(row.get("key_hash").toString()).matches("[a-f0-9]{64}");
        assertThat(row.get("request_hash").toString()).matches("[a-f0-9]{64}");
        assertThat(send("DELETE", CREATE + "/" + id, token, null, null).statusCode()).isEqualTo(204);
        assertThat(send("POST", TEXT, token, key, MESSAGE).statusCode()).isEqualTo(410);
        assertThat(count()).isZero();
    }

    @Test
    void deletionIsReplayableAndAnOldCreationCannotResurrectTheTransaction() throws Exception {
        var saved = send("POST", CREATE, token, key, EXPENSE);
        String id = JsonPath.read(saved.body(), "$.id");
        String path = CREATE + "/" + id;
        assertThat(send("DELETE", path, token, key, null).statusCode()).isEqualTo(204);
        assertThat(send("DELETE", path, token, key, null).statusCode()).isEqualTo(204);
        assertThat(send("DELETE", CREATE + "/" + UUID.randomUUID(), token, key, null).statusCode()).isEqualTo(409);
        assertThat(send("POST", CREATE, token, key, EXPENSE).statusCode()).isEqualTo(410);
        assertThat(count()).isZero();
    }

    @Test
    void validationErrorsPreviewsAndUnkeyedRequestsNeverReserveAKey() throws Exception {
        assertThat(send("POST", CREATE, token, "bad key", EXPENSE).statusCode()).isEqualTo(400);
        assertThat(send("POST", CREATE, token, "x".repeat(129), EXPENSE).statusCode()).isEqualTo(400);
        assertThat(send("POST", CREATE, token, key, EXPENSE.replace("Coffee", "x".repeat(201))).statusCode())
                .isEqualTo(400);
        assertThat(send("POST", TEXT, token, key, MESSAGE.replace("Confirmar ", "")).statusCode()).isEqualTo(200);
        assertThat(send("POST", CREATE, token, null, EXPENSE).statusCode()).isEqualTo(201);
        assertThat(send("POST", CREATE, token, null, EXPENSE).statusCode()).isEqualTo(201);
        assertThat(count()).isEqualTo(2);
        assertThat(receipts()).isZero();
    }

    @Test
    void repeatedHeadersNeverAuthorizeAWrite() throws Exception {
        var duplicate = HttpRequest.newBuilder(request("POST", CREATE, token, key, EXPENSE), (name, value) -> true)
                .header("Idempotency-Key", "another-key").build();
        assertThat(CLIENT.send(duplicate, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(400);
        assertThat(count()).isZero();
        assertThat(receipts()).isZero();
    }

    @Test
    void replayKeepsTheReceiptLockedUntilTheTransactionEnds() {
        var write = idempotency.bind(owner, Operation.CREATE, key, "expense");
        var command = new CreateTransactionCommand(TransactionType.EXPENSE, BigDecimal.TEN, "Test", "TEST");
        var original = write.create(() -> create.execute(owner, command));
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            assertThat(write.create(() -> { throw new AssertionError("duplicate"); })).isEqualTo(original);
            // Probe with a second connection, without relying on scheduler timing or sleeps.
            var unlocked = CompletableFuture.supplyAsync(() -> jdbc.queryForList("""
                    SELECT resource_id FROM financial_idempotency WHERE owner_id = ? FOR UPDATE SKIP LOCKED
                    """, UUID.class, owner)).orTimeout(5, TimeUnit.SECONDS).join();
            assertThat(unlocked).isEmpty();
        });
        assertThat(receipts()).isOne();
        assertThat(count()).isOne();
    }

    @Test
    void purgeAndConcurrentRetriesAfterExpiryCreateJustOneNewResource() throws Exception {
        assertThat(send("POST", CREATE, token, key, EXPENSE).statusCode()).isEqualTo(201);
        expire();
        var cleanup = CompletableFuture.runAsync(idempotency::purgeExpired);
        var replies = parallel(CREATE, EXPENSE.replace("Coffee", "Tea"));
        cleanup.get(10, TimeUnit.SECONDS);
        assertThat(replies).extracting(HttpResponse::statusCode).containsOnly(201);
        assertThat(replies).extracting(HttpResponse::body).containsOnly(replies.get(0).body());
        assertThat(count()).isEqualTo(2);
        assertThat(receipts()).isOne();
    }

    @Test
    void expiryAllowsANewIntentEvenBeforeCleanupAndCleanupLeavesTheLedgerAlone() throws Exception {
        assertThat(send("POST", CREATE, token, key, EXPENSE).statusCode()).isEqualTo(201);
        expire();
        assertThat(send("POST", CREATE, token, key, EXPENSE.replace("Coffee", "Tea")).statusCode()).isEqualTo(201);
        assertThat(count()).isEqualTo(2);
        assertThat(receipts()).isOne();
        expire();
        idempotency.purgeExpired();
        assertThat(receipts()).isZero();
        assertThat(count()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void auditFailureRollsBackDemoConfirmationBeforeRetry(boolean keyed) throws Exception {
        String nonce = keyed ? key : null;
        jdbc.execute("ALTER TABLE ai_interactions ADD CONSTRAINT reject_success "
                + "CHECK (owner_id <> UUID '" + owner + "' OR status <> 'SUCCESS')");
        try {
            assertThat(send("POST", TEXT, token, nonce, MESSAGE).statusCode()).isEqualTo(500);
        } finally {
            jdbc.execute("ALTER TABLE ai_interactions DROP CONSTRAINT reject_success");
        }
        assertThat(count()).isZero();
        assertThat(receipts()).isZero();
        assertThat(audits("SUCCESS")).isZero();
        assertThat(audits("ERROR")).isOne();

        assertThat(send("POST", TEXT, token, nonce, MESSAGE).statusCode()).isEqualTo(200);
        if (keyed) assertThat(send("POST", TEXT, token, nonce, MESSAGE).statusCode()).isEqualTo(200);
        assertThat(count()).isOne();
        assertThat(audits("SUCCESS")).isOne();
        assertThat(receipts()).isEqualTo(keyed ? 1 : 0);
    }

    @Test
    void aFailureAfterTheUseCaseRollsBackBothTheLedgerAndTheKey() {
        var write = idempotency.bind(owner, Operation.CREATE, key, "test");
        var command = new CreateTransactionCommand(TransactionType.EXPENSE, BigDecimal.TEN, "Test", "TEST");
        assertThatThrownBy(() -> write.create(() -> {
            create.execute(owner, command);
            throw new IllegalStateException("synthetic rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(count()).isZero();
        assertThat(receipts()).isZero();
        write.create(() -> create.execute(owner, command));
        assertThat(count()).isOne();
        assertThat(receipts()).isOne();
    }

    @Test
    void aCommittedToolSurvivesAnInterruptedAnswerAndRetrySkipsTheModel() {
        var model = mock(ChatClient.class);
        var provider = external(model, mock(TranscriptionModel.class), mock(TextToSpeechModel.class));
        modelCreatesExpenseThenFails(model);
        var first = provider.processText(owner, CONFIRM, idempotency.bind(owner, Operation.ASSISTANT_TEXT, key, CONFIRM));
        var again = provider.processText(owner, CONFIRM, idempotency.bind(owner, Operation.ASSISTANT_TEXT, key, CONFIRM));
        assertThat(first.answer()).contains("ID:").isEqualTo(again.answer());
        verify(model).prompt(REGISTRATION_PROMPT);
        assertThat(count()).isOne();
        assertThat(receipts()).isOne();
    }

    @Test
    void aRepeatedDeletionByTheAssistantReturnsTheOriginalSuccess() throws Exception {
        var created = send("POST", CREATE, token, null, EXPENSE);
        String id = JsonPath.read(created.body(), "$.id");
        String deletion = "Confirmar excluir " + id;
        var model = mock(ChatClient.class);
        var provider = external(model, mock(TranscriptionModel.class), mock(TextToSpeechModel.class));
        var prompt = mock(ChatClient.ChatClientRequestSpec.class);
        var response = mock(ChatClient.CallResponseSpec.class);
        when(model.prompt(DELETION_PROMPT)).thenReturn(prompt);
        when(prompt.tools(any(FinancialTools.class))).thenAnswer(call -> {
            FinancialTools tools = call.getArgument(0);
            tools.deleteFinancialTransaction(true);
            return prompt;
        });
        when(prompt.call()).thenReturn(response);
        when(response.content()).thenReturn("Transação excluída com sucesso.");
        for (int i = 0; i < 2; i++) {
            var write = idempotency.bind(owner, Operation.ASSISTANT_TEXT, key, deletion);
            assertThat(provider.processText(owner, deletion, write).answer()).contains("excluída");
        }
        verify(model).prompt(DELETION_PROMPT);
        assertThat(count()).isZero();
        assertThat(receipts()).isOne();
    }

    @Test
    void aSpeechFailureCannotWriteEvenWhenRetryingWithAConfirmation() {
        var model = mock(ChatClient.class);
        var transcriber = mock(TranscriptionModel.class);
        var speech = mock(TextToSpeechModel.class);
        var provider = external(model, transcriber, speech);
        byte[] bytes = {1, 2, 3};
        var audio = new ByteArrayResource(bytes);
        when(transcriber.transcribe(audio)).thenReturn(CONFIRM);
        when(speech.call(anyString())).thenThrow(new IllegalArgumentException("synthetic-private-message"))
                .thenReturn(new byte[]{5});
        assertThatThrownBy(() -> provider.processVoice(owner, audio, idempotency.voice(owner, key, bytes), true))
                .isInstanceOf(AiProviderUnavailableException.class).hasMessageNotContaining("synthetic-private-message");
        var again = provider.processVoice(owner, audio, idempotency.voice(owner, key, bytes), true);
        assertThat(again.audio()).containsExactly(5);
        assertThat(again.preview().readOnly()).isTrue();
        assertThat(again.preview().action()).isEqualTo(VoicePreview.Action.CREATE);
        verify(transcriber, times(2)).transcribe(audio);
        verify(speech, times(2)).call(again.preview().guidance());
        verifyNoInteractions(model);
        assertThat(count()).isZero();
        assertThat(receipts()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void repeatingTheSameAudioAfterARefusalCanOnlyChangeThePreview(boolean keyed) throws Exception {
        var model = mock(ChatClient.class);
        var transcriber = mock(TranscriptionModel.class);
        var speech = mock(TextToSpeechModel.class);
        var provider = external(model, transcriber, speech);
        byte[] bytes = {1, 2, 3};
        var audio = new ByteArrayResource(bytes);
        when(transcriber.transcribe(audio)).thenReturn("Não confirmar despesa de 10", CONFIRM);
        String nonce = keyed ? key : null;
        var first = provider.processVoice(owner, audio, idempotency.voice(owner, nonce, bytes), false);
        var again = provider.processVoice(owner, audio, idempotency.voice(owner, nonce, bytes), false);
        assertThat(first.preview().action()).isEqualTo(VoicePreview.Action.NONE);
        assertThat(again.preview().action()).isEqualTo(VoicePreview.Action.CREATE);
        assertThat(again.preview().amount()).isEqualTo("10.00");
        verifyNoInteractions(model, speech);
        assertThat(count()).isZero();
        assertThat(receipts()).isZero();
        assertThat(audits("SUCCESS")).isEqualTo(2);
        assertThat(send("POST", TEXT, token, nonce, MESSAGE).statusCode()).isEqualTo(200);
        assertThat(count()).isOne();
        assertThat(receipts()).isEqualTo(keyed ? 1 : 0);
    }

    @Test
    void evenAnIncorrectlyBoundVoiceChannelCannotPerformMutations() {
        var write = idempotency.bind(owner, Operation.ASSISTANT_VOICE, key, "audio");
        assertThatThrownBy(() -> write.create(() -> { throw new AssertionError(); }))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> write.delete(UUID.randomUUID(), () -> { throw new AssertionError(); }))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(receipts()).isZero();
    }

    private int audits(String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ai_interactions WHERE owner_id = ? AND status = ?",
                Integer.class, owner, status);
    }

    private OpenAiFinancialAssistant external(ChatClient client, TranscriptionModel transcriber,
                                              TextToSpeechModel speech) {
        var builder = mock(ChatClient.Builder.class);
        when(builder.defaultSystem(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(client);
        return new OpenAiFinancialAssistant(builder, factory, transcriber, speech, audit, new AiCommandPolicy());
    }

    private static void modelCreatesExpenseThenFails(ChatClient client) {
        var prompt = mock(ChatClient.ChatClientRequestSpec.class);
        when(client.prompt(REGISTRATION_PROMPT)).thenReturn(prompt);
        when(prompt.tools(any(FinancialTools.class))).thenAnswer(call -> {
            FinancialTools tools = call.getArgument(0);
            CompletableFuture.supplyAsync(() -> tools.registerTransaction("EXPENSE", BigDecimal.TEN, true)).get(10, TimeUnit.SECONDS);
            throw new IllegalArgumentException("synthetic-private-message");
        });
    }

    private void expire() {
        jdbc.update("UPDATE financial_idempotency SET expires_at = CURRENT_TIMESTAMP WHERE owner_id = ?", owner);
    }

    private int receipts() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM financial_idempotency WHERE owner_id = ?", Integer.class, owner);
    }

    private int count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM financial_transactions WHERE owner_id = ?", Integer.class, owner);
    }

    private List<HttpResponse<String>> parallel(String path, String body) throws Exception {
        var requests = IntStream.range(0, 6).mapToObj(i ->
                CLIENT.sendAsync(request("POST", path, token, key, body), HttpResponse.BodyHandlers.ofString())).toList();
        CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).get(25, TimeUnit.SECONDS);
        return requests.stream().map(CompletableFuture::join).toList();
    }

    private HttpResponse<String> send(String method, String path, String bearer, String nonce, String body)
            throws Exception {
        return CLIENT.send(request(method, path, bearer, nonce, body), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, String bearer, String nonce, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + bearer)
                .header("Content-Type", "application/json");
        if (nonce != null) request.header("Idempotency-Key", nonce);
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build();
    }
}
