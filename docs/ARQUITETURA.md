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

O interpretador local chama os casos de uso diretamente. Na integração externa, [FinancialTools](../src/main/java/com/mauriciotaguchi/smartbudget/infrastructure/ai/FinancialTools.java) confere a operação proposta com os dados autorizados pelo usuário. Uma ferramenta que receba `confirmed=true` ainda precisa apresentar o mesmo tipo e valor, ou o UUID exato para exclusão. A autorização é consumida na primeira tentativa permitida e vale apenas naquela requisição.

## Limites do controle

- Duas requisições iguais podem gerar dois lançamentos. Para repetir uma chamada após uma falha de rede, consulte primeiro o extrato.
- O reconhecimento de intenções usa regras. As rotas HTTP diretas recebem os campos da operação e dispensam a interpretação de texto.
- A auditoria mascara e-mails e sequências compatíveis com dados de pagamento. Outros trechos da mensagem podem continuar visíveis. O perfil externo também transmite conteúdo ao provedor.
- O Flyway controla as migrações. O Hibernate verifica o esquema. O [procedimento para dados legados](ITEM1_ACCESS_CONTROL.md) mantém os registros sem proprietário fora do alcance da API.
