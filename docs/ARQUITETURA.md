# Arquitetura

```mermaid
flowchart TD
    Client[Cliente HTTP] --> Request[Request ID + token individual]
    Request --> Controllers[Controllers REST]
    Controllers --> Assistant[FinancialAssistant]
    Assistant --> Policy[AiCommandPolicy]
    Policy --> Demo[Interpretador local]
    Policy -->|Escrita confirmada no perfil externo| OpenAI[Spring AI / OpenAI]
    OpenAI --> Tools[FinancialTools]
    Demo --> UseCases[Casos de uso]
    Tools --> UseCases
    UseCases --> Port[TransactionRepository com proprietário]
    Port --> Jpa[Adapter Spring Data JPA]
    Jpa --> H2[(H2 dev/test)]
    Jpa --> Pg[(PostgreSQL prod)]
    Assistant --> Audit[Metadados de auditoria por conta]
```

## Da mensagem ao lançamento

A autenticação resolve o UUID do titular antes de interpretar o texto. Esse UUID acompanha as chamadas de leitura e de escrita. Uma conta administrativa segue a mesma regra.

[AiCommandPolicy](../src/main/java/com/mauriciotaguchi/smartbudget/infrastructure/ai/AiCommandPolicy.java) limita a entrada a 2.000 caracteres e recusa alguns padrões conhecidos de instruções indevidas. Para autorizar uma criação, extrai o tipo e o valor da mensagem atual. [Reais](../src/main/java/com/mauriciotaguchi/smartbudget/infrastructure/ai/Reais.java) valida o valor inteiro antes de convertê-lo em `BigDecimal`. Assim, um valor malformado como `1.200,501` não vira um lançamento de R$ 1.200,50.

Para gravar, a instrução inteira precisa corresponder ao formato de confirmação. A política normaliza os espaços horizontais, inclusive U+00A0 e U+202F, e captura o número junto do tipo. Em `Confirmar despesa de 89,90 em 2 parcelas`, o segundo número impede a confirmação. Expressões como `90 centavos`, `3 mil reais`, `caso o boleto seja pago` e `mas desisti` também impedem a gravação.

O formato básico é `CONFIRMAR despesa de R$ 89,90` ou `CONFIRMO receita de 1200`. O valor aceita `real` ou `reais` depois do número. A política admite complementos conhecidos como `com café`, `com mercado` e `com reembolso de gastos`. Para uma categoria personalizada, termine com `na categoria` e um identificador que começa por letra e pode conter letras, dígitos, hífens e sublinhados. Para descrições livres, use os campos separados em `POST /api/transactions`.

Em ambos os perfis, [LocalFinancialQueries](../src/main/java/com/mauriciotaguchi/smartbudget/infrastructure/ai/LocalFinancialQueries.java) atende consultas e prévias por texto no servidor. A busca por números em texto livre só serve para validar prévias. Uma criação confirmada usa o valor e a categoria extraídos localmente e uma descrição padronizada.

No perfil `openai`, apenas uma confirmação válida permite chamar o chat com [FinancialTools](../src/main/java/com/mauriciotaguchi/smartbudget/infrastructure/ai/FinancialTools.java). As duas ferramentas disponíveis são de escrita. A criação exige `confirmed=true` e o mesmo tipo e valor. A exclusão exige `confirmed=true` e usa o UUID que o servidor extraiu da confirmação. O modelo não recebe nem escolhe esse UUID. A primeira tentativa autorizada consome a permissão daquela requisição.

O retorno direto da ferramenta é uma frase fixa. A aplicação só informa sucesso após a conclusão da operação ou a recuperação de seu recibo. Se faltar essa evidência, uma resposta afirmativa do modelo resulta em HTTP 503. Consulte [quais dados chegam ao provedor](PRIVACIDADE.md#perfil-externo).

O domínio confere os limites de `NUMERIC(19, 2)` antes da persistência. O primeiro valor que arredondaria para 18 dígitos inteiros é `99999999999999999.995`. A descrição admite até 200 caracteres e a categoria até 80 depois da normalização. Uma violação devolve HTTP 400 sem enviar o conteúdo ao banco de transações. A auditoria de falhas grava o estado `ERROR` sem a mensagem de exceção.

## Confirmação, extrato e inicialização

A transcrição é uma sugestão. Uma chamada de voz, inclusive com a palavra “confirmar”, não recebe permissão para alterar o extrato. O titular pode revisar a sugestão em `/api/assistant/voice/preview` antes de autorizar uma operação por texto.

Nas alterações feitas pelo assistente, o registro de sucesso, a mudança financeira e o recibo opcional compartilham a mesma transação. Uma falha de auditoria nessa etapa desfaz os três. As chamadas ao provedor ficam fora da transação de escrita.

A listagem ordena por data da movimentação e usa o identificador para desempatar. O banco calcula a soma e a quantidade por tipo para o resumo. A página exibida não limita o saldo. Na inicialização, a aplicação prepara o esquema e valida a conta administrativa antes de aceitar conexões.

## Limites do controle

- A [chave de idempotência](IDEMPOTENCY.md) protege o reenvio da mesma operação na mesma conta por 24 horas. Sem a chave ou após a expiração, consulte o extrato antes de tentar de novo.
- O reconhecimento de intenções usa regras. As rotas HTTP diretas recebem os campos da operação e dispensam a interpretação de texto.
- A auditoria ativa guarda somente proprietário, identificador, canal, modo, estado e instante. O perfil externo transmite conteúdo ao provedor. Consulte o [guia de privacidade](PRIVACIDADE.md) antes de ativá-lo ou de migrar registros antigos.
- O Flyway controla as migrações. O Hibernate verifica o esquema. O [procedimento para dados legados](ITEM1_ACCESS_CONTROL.md) mantém os registros sem proprietário fora do alcance da API.
