package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.jayway.jsonpath.JsonPath;
import com.mauriciotaguchi.smartbudget.infrastructure.security.OpaqueTokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.audio.transcription.TranscriptionModel;
import org.springframework.ai.audio.tts.TextToSpeechModel;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ActiveProfiles({"openai", "test"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.ai.model.chat=none", "spring.ai.chat.client.enabled=false",
        "spring.ai.model.audio.transcription=none", "spring.ai.model.audio.speech=none"
})
class ExternalAssistantHttpTest {
    private static final String ADMIN = new OpaqueTokenService().generate();
    private static final String DB = "jdbc:h2:mem:assistant_" + UUID.randomUUID();
    private static final String CREATE = "CONFIRMAR despesa de 10";
    private static final HttpClient CLIENT = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5)).build();

    @TestConfiguration
    static class LocalProvider {
        @Bean
        ChatClient.Builder builder(ChatClient chat) {
            var builder = mock(ChatClient.Builder.class);
            when(builder.defaultSystem(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(chat);
            return builder;
        }
    }

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> DB);
        properties.add("app.security.bootstrap-admin-token", () -> ADMIN);
    }

    @MockitoBean private ChatClient chat;
    @MockitoBean private TranscriptionModel transcription;
    @MockitoBean private TextToSpeechModel speech;
    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private final String key = UUID.randomUUID().toString();
    private String token;
    private UUID owner;

    @BeforeEach
    void account() throws Exception {
        var account = request("/admin/principals", ADMIN, null)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"test-" + UUID.randomUUID()
                        + "\",\"role\":\"USER\"}")).build();
        var response = send(account);
        assertThat(response.statusCode()).isEqualTo(201);
        token = JsonPath.read(response.body(), "$.token");
        owner = UUID.fromString(JsonPath.read(response.body(), "$.id"));
    }

    @Test
    void voicePreviewAndMp3RequireAuthenticationAndCannotExecuteOrExposeRawSpeech() throws Exception {
        UUID id = UUID.randomUUID();
        String preview = "/assistant/voice/preview";
        assertThat(send(audio(preview, null)).statusCode()).isEqualTo(401);
        verifyNoInteractions(transcription, chat, speech);
        when(transcription.transcribe(any(Resource.class))).thenReturn(
                "Não confirmar despesa de 10", "CONFIRMAR despesa de 10 na categoria PARTICULAR",
                "CONFIRMAR excluir " + id, "CONFIRMAR excluir " + id);
        when(speech.call(anyString())).thenReturn(new byte[]{5});

        var negative = send(audio(preview, token));
        assertThat(negative.statusCode()).isEqualTo(200);
        assertThat(negative.body()).contains("\"action\":\"NONE\"").doesNotContain("Não confirmar");
        var creation = send(audio(preview, token));
        assertThat(creation.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(creation.headers().firstValue("X-Assistant-Read-Only")).contains("true");
        assertThat(creation.body()).contains("\"readOnly\":true", "\"action\":\"CREATE\"", "\"type\":\"EXPENSE\"",
                "\"amount\":\"10.00\"", "\"category\":\"PARTICULAR\"").doesNotContain("transcript", "CONFIRMAR despesa");
        var deletion = send(audio(preview, token));
        assertThat(deletion.body()).contains("\"action\":\"DELETE\"", id.toString(), "CONFIRMAR excluir");
        verifyNoInteractions(speech, chat);

        var mp3 = send(audio("/assistant/voice", token));
        assertThat(mp3.statusCode()).isEqualTo(200);
        assertThat(mp3.headers().firstValue("Content-Type")).contains("audio/mpeg");
        assertThat(mp3.headers().firstValue("X-Assistant-Read-Only")).contains("true");
        verify(speech).call(argThat((String prompt) -> prompt.contains("texto") && prompt.contains("CONFIRMAR")
                && !prompt.contains(id.toString()) && !prompt.contains("PARTICULAR")));
        verifyNoInteractions(chat);
        assertState(0, 0, 4);
    }

    @Test
    void invalidCategoryCannotProduceAPreviewOrSendTheAmountToChat() throws Exception {
        for (String category : new String[]{"A".repeat(81), "ß".repeat(41), "EXTRATO" + "X".repeat(80)}) {
            String command = "Despesa de 10 na categoria " + category;
            assertThat(send(text(command, key)).statusCode()).isEqualTo(400);
            assertThat(send(text("CONFIRMAR " + command, key)).statusCode()).isEqualTo(400);
            when(transcription.transcribe(any(Resource.class))).thenReturn(command);
            assertThat(send(audio("/assistant/voice/preview", token)).statusCode()).isEqualTo(400);
        }
        verifyNoInteractions(chat, speech);
        assertState(0, 0, 0);
    }

    @Test
    void directCreationRejectsInvisibleFieldsAndEmbeddedNullsBeforeWriting() throws Exception {
        String template = """
                {"type":"EXPENSE","amount":10,"category":"%s","description":"%s"}
                """;
        for (String invalid : new String[]{"\\u00a0\\u202f", "A\\u0000B"}) {
            for (String body : new String[]{template.formatted(invalid, "B"), template.formatted("A", invalid)}) {
                var post = request("/transactions", token, key).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build();
                assertThat(send(post).statusCode()).isEqualTo(400);
            }
        }
        verifyNoInteractions(chat, speech, transcription);
        assertState(0, 0, 0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bothMutationsRollBackOnAuditFailureAndCanBeRetried(boolean keyed) throws Exception {
        modelInvokesToolThenDisconnects();
        String nonce = keyed ? key : null;
        assertFailedAudit(text(CREATE, nonce));
        assertState(0, 0, 0);
        assertThat(send(text(CREATE, nonce)).statusCode()).isEqualTo(200);
        if (keyed) assertThat(send(text(CREATE, nonce)).statusCode()).isEqualTo(200);
        assertState(1, keyed ? 1 : 0, 1);

        String delete = deletion();
        String deleteKey = keyed ? UUID.randomUUID().toString() : null;
        assertFailedAudit(text(delete, deleteKey));
        assertState(1, keyed ? 1 : 0, 1);
        assertThat(send(text(delete, deleteKey)).statusCode()).isEqualTo(200);
        if (keyed) assertThat(send(text(delete, deleteKey)).statusCode()).isEqualTo(200);
        assertState(0, keyed ? 2 : 0, 2);
    }

    @Test
    void concurrentCallbacksAndReplaysWriteOneAuditPerMutation() throws Exception {
        modelInvokesToolThenDisconnects();
        repeat(text(CREATE, key));
        assertState(1, 1, 1);
        repeat(text(deletion(), UUID.randomUUID().toString()));
        assertState(0, 2, 2);
    }

    private String deletion() {
        return "CONFIRMAR excluir " + jdbc.queryForObject("SELECT id FROM financial_transactions WHERE owner_id = ?",
                UUID.class, owner);
    }

    private void assertFailedAudit(HttpRequest request) throws Exception {
        int previous = count("SELECT COUNT(*) FROM ai_interactions WHERE owner_id = ? AND status = 'ERROR'");
        jdbc.execute("ALTER TABLE ai_interactions ADD CONSTRAINT reject_success CHECK "
                + "(owner_id <> UUID '" + owner + "' OR status <> 'SUCCESS' OR id <= "
                + jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM ai_interactions", Long.class) + ")");
        try {
            assertThat(send(request).statusCode()).isEqualTo(500);
        } finally {
            jdbc.execute("ALTER TABLE ai_interactions DROP CONSTRAINT reject_success");
        }
        assertThat(count("SELECT COUNT(*) FROM ai_interactions WHERE owner_id = ? AND status = 'ERROR'"))
                .isEqualTo(previous + 1);
    }

    private void assertState(int transactions, int receipts, int events) {
        assertThat(count("SELECT COUNT(*) FROM financial_transactions WHERE owner_id = ?")).isEqualTo(transactions);
        assertThat(count("SELECT COUNT(*) FROM financial_idempotency WHERE owner_id = ?")).isEqualTo(receipts);
        assertThat(count("SELECT COUNT(*) FROM ai_interactions WHERE owner_id = ? AND status = 'SUCCESS' "
                + "AND mode = 'openai'")).isEqualTo(events);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class, owner);
    }

    private void modelInvokesToolThenDisconnects() {
        when(chat.prompt(anyString())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            String command = invocation.getArgument(0);
            var prompt = mock(ChatClient.ChatClientRequestSpec.class);
            when(prompt.tools(any(FinancialTools.class))).thenAnswer(call -> {
                FinancialTools tools = call.getArgument(0);
                if (command.equals("CONFIRMAR EXCLUSÃO")) tools.deleteFinancialTransaction(true);
                else tools.registerTransaction("EXPENSE", BigDecimal.TEN, true);
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                throw new IllegalStateException("synthetic disconnect");
            });
            return prompt;
        });
    }

    private HttpRequest audio(String path, String bearer) {
        String body = "--sample\r\nContent-Disposition: form-data; name=\"audio\"; filename=\"sample.mp3\"\r\n"
                + "Content-Type: audio/mpeg\r\n\r\nsample\r\n--sample--\r\n";
        return request(path, bearer, key).header("Content-Type", "multipart/form-data; boundary=sample")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private HttpRequest text(String message, String nonce) {
        return request("/assistant/text", token, nonce).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"" + message + "\"}")).build();
    }

    private HttpRequest.Builder request(String path, String bearer, String nonce) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api" + path))
                .timeout(Duration.ofSeconds(20));
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        if (nonce != null) request.header("Idempotency-Key", nonce);
        return request;
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void repeat(HttpRequest request) throws Exception {
        var calls = IntStream.range(0, 4).mapToObj(i ->
                CLIENT.sendAsync(request, HttpResponse.BodyHandlers.discarding())).toList();
        CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new)).get(25, TimeUnit.SECONDS);
        assertThat(calls).allSatisfy(c -> assertThat(c.join().statusCode()).isEqualTo(200));
    }
}
