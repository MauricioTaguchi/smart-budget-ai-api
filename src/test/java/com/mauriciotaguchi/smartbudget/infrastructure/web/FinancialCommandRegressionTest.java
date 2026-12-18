package com.mauriciotaguchi.smartbudget.infrastructure.web;

import com.mauriciotaguchi.smartbudget.infrastructure.security.OpaqueTokenService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.main.banner-mode=off"
})
class FinancialCommandRegressionTest {
    private static final String TOKEN = new OpaqueTokenService().generate();
    private static final String DATABASE = "jdbc:h2:mem:limits_" + UUID.randomUUID();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> DATABASE);
        properties.add("app.security.bootstrap-admin-token", () -> TOKEN);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @ParameterizedTest
    @ValueSource(strings = {
            "Confirmar despesa de 89,90 em 2 parcelas",
            "Confirmar despesa de\u00A089,90 em 2 parcelas",
            "Confirmar despesa de\u202F89,90 em 2 parcelas"
    })
    void twoNumbersMustBeRejectedRegardlessOfSpacing(String message) throws Exception {
        long before = count();
        int status = command(message);
        assertThat(count()).as("Quantidade após o comando ambíguo").isEqualTo(before);
        assertThat(status).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Confirmar receita de 3 mil reais",
            "Confirmar despesa de 90 centavos",
            "Confirmar despesa de 10 dólares",
            "Confirmar despesa de 180 caso o boleto seja pago",
            "Confirmar despesa de 30 mas desisti",
            "Confirmar despesa de 30 com mercado na categoria COMPRAS se eu pagar",
            "Confirmar despesa de 30 com mercado na categoria COMPRAS cancele",
            "Não confirmar despesa de 89,90"
    })
    void unsupportedUnitsAndUncertainIntentMustNotWrite(String message) throws Exception {
        long before = count();
        int status = command(message);
        assertThat(count()).as("Quantidade após o comando").isEqualTo(before);
        // Permite tanto uma prévia quanto a rejeição explícita do comando.
        assertThat(status).isIn(200, 400);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Confirmar despesa de R$ 89,90",
            "Confirmar despesa de\u00a089,90",
            "Confirmar despesa de\u202fR$\u202f89,90",
            "Confirmo: registrar uma despesa de 89,90 reais com café na categoria ALIMENTAÇÃO."
    })
    void explicitConfirmationSavesTheExactAmount(String message) throws Exception {
        long before = count();
        long exact = exactExpenses();
        assertThat(command(message)).isEqualTo(200);
        assertThat(count()).isEqualTo(before + 1);
        assertThat(exactExpenses()).isEqualTo(exact + 1);
    }

    @Test
    void directCreationValidatesTextAfterUppercasingAndTheLastRepresentableCent() throws Exception {
        long before = count();
        String body = """
                {"description":"%s","category":"%s","type":"EXPENSE","amount":99999999999999999.994}
                """;
        assertThat(post("/api/transactions", body.formatted("D", "ß".repeat(41)))).isEqualTo(400);
        assertThat(count()).isEqualTo(before);
        assertThat(post("/api/transactions", body.formatted("D".repeat(200), "C".repeat(80)))).isEqualTo(201);
        assertThat(count()).isEqualTo(before + 1);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM financial_transactions
                WHERE transaction_amount = 99999999999999999.99
                """, Long.class)).isOne();
    }

    private long exactExpenses() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM financial_transactions
                WHERE type = 'EXPENSE' AND transaction_amount = 89.90
                """, Long.class);
    }

    private int command(String message) throws Exception {
        return post("/api/assistant/text", "{\"message\":\"" + message + "\"}");
    }

    @ParameterizedTest
    @ExtendWith(OutputCaptureExtension.class)
    @CsvSource({
            "201, 1, 10.00",
            "1, 81, 10.00",
            "1, 1, 100000000000000000.00",
            "1, 1, 99999999999999999.995"
    })
    void directCreationRejectsColumnOverflow(int descriptionLength, int categoryLength,
                                             String amount, CapturedOutput output) throws Exception {
        long before = count();
        String body = """
                {"description":"%s","category":"%s","type":"EXPENSE","amount":%s}
                """.formatted("D".repeat(descriptionLength), "C".repeat(categoryLength), amount);
        int status = post("/api/transactions", body);
        assertThat(count()).isEqualTo(before);
        assertThat(status).isEqualTo(400);
        assertThat(output.getAll()).doesNotContain("D".repeat(16), "C".repeat(16),
                "100000000000000000.00", "99999999999999999.995");
    }

    private int post(String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private long count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM financial_transactions", Long.class);
    }
}
