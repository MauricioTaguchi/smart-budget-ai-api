# Arquitetura

```mermaid
flowchart TD
    Client[Cliente HTTP] --> Request[Request ID + token individual]
    Request --> Controllers[Controllers REST]
    Controllers --> Assistant[FinancialAssistant]
    Assistant --> Policy[AiCommandPolicy]
    Policy --> Demo[Interpretador local]
    Policy --> OpenAI[Spring AI / OpenAI]
    OpenAI --> Tools[FinancialTools]
    Demo --> UseCases[Casos de uso]
    Tools --> UseCases
    UseCases --> Port[TransactionRepository com proprietário]
    Port --> Jpa[Adapter Spring Data JPA]
    Jpa --> H2[(H2 dev/test)]
    Jpa --> Pg[(PostgreSQL prod)]
    Assistant --> Audit[Auditoria por conta com mascaramento]
```

## Da mensagem ao lançamento

A autenticação resolve o UUID do titular antes de interpretar o texto. Esse UUID acompanha as chamadas de leitura e de escrita. Uma conta administrativa segue a mesma regra.

[AiCommandPolicy](../src/main/java/com/mauriciotaguchi/smartbudget/infrastructure/ai/AiCommandPolicy.java) limita a entrada a 2.000 caracteres e recusa alguns padrões conhecidos de instruções indevidas. Para autorizar uma criação, extrai o tipo e o valor da mensagem atual. [Reais](../src/main/java/com/mauriciotaguchi/smartbudget/infrastructure/ai/Reais.java) valida o valor inteiro antes de convertê-lo em `BigDecimal`. Assim, um valor malformado como `1.200,501` não vira um lançamento de R$ 1.200,50.

Para gravar, a instrução inteira precisa corresponder ao formato de confirmação. A política normaliza os espaços horizontais, inclusive U+00A0 e U+202F, e captura o número junto do tipo. Em `Confirmar despesa de 89,90 em 2 parcelas`, o segundo número impede a confirmação. Expressões como `90 centavos`, `3 mil reais`, `caso o boleto seja pago` e `mas desisti` também impedem a gravação.

O formato básico é `CONFIRMAR despesa de R$ 89,90` ou `CONFIRMO receita de 1200`. O valor aceita `real` ou `reais` depois do número. A política admite complementos conhecidos como `com café`, `com mercado` e `com reembolso de gastos`. Para uma categoria personalizada, termine com `na categoria` e um identificador que começa por letra e pode conter letras, dígitos, hífens e sublinhados. Para descrições livres, use os campos separados em `POST /api/transactions`.

O interpretador local usa diretamente o valor capturado pela política. A busca por números em texto livre só serve para validar prévias. Na integração externa, [FinancialTools](../src/main/java/com/mauriciotaguchi/smartbudget/infrastructure/ai/FinancialTools.java) confere a operação proposta com os dados autorizados pelo usuário. Uma ferramenta que receba `confirmed=true` ainda precisa apresentar o mesmo tipo e valor, ou o UUID exato para exclusão. A autorização é consumida na primeira tentativa permitida e vale apenas naquela requisição.

O domínio confere os limites de `NUMERIC(19, 2)` antes da persistência. O primeiro valor que arredondaria para 18 dígitos inteiros é `99999999999999999.995`. A descrição admite até 200 caracteres e a categoria até 80 depois da normalização. Uma violação devolve HTTP 400 sem enviar o conteúdo ao banco de transações. A auditoria de falhas do assistente guarda um motivo genérico para evitar a cópia de mensagens de exceção.

## Limites do controle

- Duas requisições iguais podem gerar dois lançamentos. Para repetir uma chamada após uma falha de rede, consulte primeiro o extrato.
- O reconhecimento de intenções usa regras. As rotas HTTP diretas recebem os campos da operação e dispensam a interpretação de texto.
- A auditoria mascara e-mails e sequências compatíveis com dados de pagamento. Outros trechos da mensagem podem continuar visíveis. O perfil externo também transmite conteúdo ao provedor.
- O Flyway controla as migrações. O Hibernate verifica o esquema. O [procedimento para dados legados](ITEM1_ACCESS_CONTROL.md) mantém os registros sem proprietário fora do alcance da API.
