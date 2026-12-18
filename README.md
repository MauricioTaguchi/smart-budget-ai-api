# Smart Budget AI API

Ao digitar “não confirmar despesa de 89,90”, eu espero que o saldo continue igual. Esse caso virou um [teste da API](src/test/java/com/mauriciotaguchi/smartbudget/infrastructure/web/PrincipalSecurityHttpIntegrationTest.java). O ponto central é decidir quando uma frase em português autoriza um lançamento.

| Mensagem no modo local | Efeito no extrato |
|---|---|
| `Despesa de 89,90 com mercado` | Mostra uma prévia. |
| `Não confirmar despesa de 89,90` | Mantém o saldo e a quantidade de lançamentos. |
| `Confirmar receita de 1.200,50` | Soma R$ 1.200,50. |
| `Confirmar despesa de 89.90` | Subtrai R$ 89,90. |
| `Confirmar despesa de 30 ou 40` | Recusa os dois valores na mesma instrução. |
| `Confirmar despesa de 89,90 em 2 parcelas` | Retorna HTTP 400. A quantidade de parcelas não vira o valor da despesa. |
| `Confirmar despesa de 90 centavos` | Mantém o saldo. Para registrar, use `Confirmar despesa de 0,90`. |
| `Confirmar receita de 3 mil reais` | Mantém o saldo. Para registrar, use `Confirmar receita de 3000`. |
| `Confirmar despesa de 30 mas desisti` | Mantém o saldo. |

O interpretador local usa regras em Java 17. O ponto em `1.200` separa milhares. Em `89.90`, separa centavos. O exemplo abaixo funciona sem chave externa.

## Conferir o saldo em um banco descartável

Use JDK 17 e uma sessão nova do PowerShell no Windows. Na raiz do projeto, gere a credencial do primeiro administrador e inicie o servidor em outra janela. O exemplo força o modo local e um H2 em memória. Ao parar a aplicação, o banco é descartado.

```powershell
$bootstrapBytes = New-Object byte[] 32
$bootstrapRandom = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try { $bootstrapRandom.GetBytes($bootstrapBytes) } finally { $bootstrapRandom.Dispose() }
$env:APP_BOOTSTRAP_ADMIN_TOKEN = [Convert]::ToBase64String($bootstrapBytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')
$env:APP_BOOTSTRAP_ADMIN_USERNAME = 'bootstrap-admin'
$adminHeaders = @{ Authorization = "Bearer $env:APP_BOOTSTRAP_ADMIN_TOKEN" }
$env:SPRING_DATASOURCE_URL = 'jdbc:h2:mem:smartbudget_demo'
$env:SPRING_PROFILES_ACTIVE = 'demo'
Start-Process -FilePath '.\mvnw.cmd' -ArgumentList 'spring-boot:run'
Remove-Item Env:APP_BOOTSTRAP_ADMIN_TOKEN, Env:APP_BOOTSTRAP_ADMIN_USERNAME
Remove-Item Env:SPRING_DATASOURCE_URL, Env:SPRING_PROFILES_ACTIVE
```

Quando `http://127.0.0.1:8080/actuator/health/readiness` responder com `UP`, use a mesma sessão para criar a conta de teste. Evite exibir `$principal`, que contém o token individual.

```powershell
$api = 'http://127.0.0.1:8080/api'
$principal = Invoke-RestMethod -Method Post -Uri "$api/admin/principals" `
  -Headers $adminHeaders -ContentType 'application/json' `
  -Body '{"username":"finance-user-01","role":"USER"}'
$userHeaders = @{ Authorization = "Bearer $($principal.token)" }

function Send-BudgetCommand([string]$Message) {
  $body = @{ message = $Message } | ConvertTo-Json
  Invoke-RestMethod -Method Post -Uri "$api/assistant/text" -Headers $userHeaders `
    -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body))
}

Send-BudgetCommand 'Não confirmar despesa de 89,90'
Invoke-RestMethod -Uri "$api/transactions/summary" -Headers $userHeaders

Send-BudgetCommand 'Confirmar receita de 1.200,50'
Send-BudgetCommand 'Confirmar despesa de 89.90'
Invoke-RestMethod -Uri "$api/transactions/summary" -Headers $userHeaders
```

A primeira consulta deve indicar zero lançamentos. Na segunda, confira `transactionCount = 2` e `balance = 1110.60`. O arquivo [requests.http](requests.http) permite repetir a sequência uma requisição por vez.

## O que a confirmação autoriza

Comece com `CONFIRMAR` ou `CONFIRMO`, indique o tipo e escreva um único valor numérico em reais. Para escolher a categoria, use uma palavra, como em `Confirmar despesa de R$ 89,90 na categoria ALIMENTAÇÃO`. Para nomes compostos, use hífen ou sublinhado. O assistente aceita até duas casas decimais e trata espaços comuns e inseparáveis da mesma forma.

A categoria pode ter até 80 caracteres após a conversão para maiúsculas. A mesma regra vale para as prévias por texto e voz. Em `Despesa de 10 na categoria EXTRATO`, a palavra `EXTRATO` identifica a categoria e o assistente mostra apenas a prévia.

Condições, desistências, outras moedas, multiplicadores e texto livre depois da instrução impedem a gravação. A auditoria registra o evento de uma prévia sem guardar o texto ou alterar o extrato.

**Para repetir uma operação após falha de rede**, envie `Idempotency-Key` desde a primeira tentativa. Gere um UUID por operação e reutilize a mesma chave, conta, rota e conteúdo por até 24 horas. O servidor aplica a mudança financeira uma só vez, mesmo com pedidos simultâneos. Sem a chave, o reenvio pode duplicar o lançamento. Consulte [exemplos e respostas de conflito](docs/IDEMPOTENCY.md).

No modo local, a exclusão está disponível pela rota HTTP. No perfil `openai`, a ferramenta de exclusão exige `CONFIRMAR excluir <UUID>`. As rotas diretas de criação e exclusão usam a autenticação da API e dispensam a confirmação por texto. Leia [como o servidor confere cada operação](docs/ARQUITETURA.md).

Em `POST /api/transactions`, envie `amount` como número JSON, por exemplo `89.90`, sem aspas. Descrição e categoria precisam de conteúdo visível e não podem conter caracteres de controle. A API recusa números e booleanos em campos de texto, inclusive em `username` e `message`.

Em `POST /api/transactions`, use `amount` a partir de 0,01. A API arredonda para centavos com `HALF_UP` e aceita até 17 dígitos inteiros depois do arredondamento. A descrição admite 200 caracteres e a categoria, 80, após remover espaços nas pontas e converter a categoria em maiúsculas. Exceder esses limites retorna HTTP 400 antes da gravação.

## Conferir uma sugestão por voz

As rotas de voz exigem o perfil `openai` e a credencial do titular. Se o aplicativo usava áudio para lançar ou excluir uma transação, ajuste o fluxo antes de atualizar.

1. Envie o campo `audio` como `multipart/form-data` para `POST /api/assistant/voice/preview`. A resposta em JSON traz uma sugestão, com `readOnly` igual a `true`. A rota anterior, `POST /api/assistant/voice`, devolve uma orientação em MP3.
2. Confira o tipo, o valor e a categoria ou o identificador de exclusão. Uma transcrição pode omitir uma palavra como “não”. Se receber `NONE`, peça esclarecimento. Em caso de `PREVIOUS`, consulte o extrato para verificar uma operação anterior à atualização.
3. Somente depois da aprovação da pessoa, envie uma nova mensagem a `POST /api/assistant/text`. Um exemplo é `Confirmar despesa de 10,00 na categoria MERCADO`. Use uma chave de reenvio própria para essa confirmação. Não transforme a sugestão em uma confirmação automática.

## Extrato e saldo

`GET /api/transactions?page=0&size=50` devolve uma lista com as transações mais recentes da conta. Os cabeçalhos `X-Page`, `X-Page-Size` e `X-Has-Next` indicam a posição, o tamanho e se há outra página. Sem parâmetros, a primeira página tem índice zero e traz até 50 itens. O máximo é 100. Se houver novas movimentações entre consultas, a posição dos itens poderá mudar.

Para obter o saldo completo, use `GET /api/transactions/summary`. O banco calcula os totais de todas as páginas, separados por titular. As novas datas em `occurredAt` e `createdAt` usam UTC e mantêm o formato sem sufixo. Para interpretar dados anteriores, confirme o fuso do servidor de origem. A atualização preserva os horários históricos.

## Configuração e dados existentes

- **Execução direta.** Sem a variável do exemplo, o H2 usa o arquivo local em `./data/smartbudget`. O servidor escuta em `127.0.0.1`. Para acesso remoto, use um proxy HTTPS e restrinja a porta da aplicação.
- **Credenciais.** O primeiro administrador exige um token aleatório de 32 bytes em Base64 URL-safe sem padding. Guarde os tokens de uma instalação persistente em um cofre. Só aparecem na criação ou rotação. Trocar a variável de inicialização não redefine uma conta existente.
- **Texto e voz com provedor externo.** O perfil `openai` exige `OPENAI_API_KEY`. Extrato, saldo e prévias por texto são locais. O chat recebe apenas o tipo e valor da criação confirmada ou a instrução de exclusão sem UUID. A transcrição recebe o áudio original e a síntese usa frases fixas. Consulte os [limites de envio](docs/PRIVACIDADE.md#perfil-externo). O token individual da API continua obrigatório. Exporte os segredos no processo. O Spring Boot não lê `.env.local` automaticamente.
- **PostgreSQL.** O [Compose](compose.yaml) ativa `prod,openai` e publica a porta apenas na máquina local. Para um banco novo, configure os segredos em uma cópia local de `.env.example` chamada `.env`, execute `mvn package` e depois `docker compose up --build`.
- **Migração.** Antes de conectar uma base existente, faça backup e ensaie a restauração e as migrações conforme o [guia de acesso](docs/ITEM1_ACCESS_CONTROL.md). O Flyway exige verificação explícita do esquema legado. Registros sem proprietário ficam preservados e fora das consultas da API.

## Consultas e operação

“Últimos gastos” lista somente despesas, com até 50 itens por página. “Quanto gastei ontem?” soma as despesas do dia anterior em UTC. Veja [períodos aceitos e paginação](docs/CONSULTAS.md).

O perfil `prod` exige PostgreSQL com endereço e credenciais explícitos. Consulte o [ensaio de recuperação](docs/RECUPERACAO.md), as [métricas e cotas por conta](docs/OPERACAO.md) e o [contrato OpenAPI com Swagger UI local](docs/api/README.md).

## Rotas

| Método | Endpoint | Acesso e função |
|---|---|---|
| POST | `/api/admin/principals` | `ADMIN`: cria uma conta e entrega o token uma vez |
| GET | `/api/admin/principals` | `ADMIN`: lista identidades, sem token nem hash |
| POST | `/api/admin/principals/{id}/rotate-token` | `ADMIN`: substitui o token, reativa a conta e entrega o novo uma vez |
| POST | `/api/admin/principals/{id}/revoke` | `ADMIN`: revoga o acesso da conta |
| POST | `/api/assistant/text` | autenticado: interpreta comando no próprio escopo |
| POST | `/api/assistant/voice` | orientação em MP3, sem efetivar operações |
| POST | `/api/assistant/voice/preview` | prévia em JSON, sem efetivar operações |
| POST | `/api/transactions` | autenticado: cria transação com proprietário obtido da autenticação |
| GET | `/api/transactions` | autenticado: lista as próprias transações por página |
| GET | `/api/transactions/summary` | autenticado: resume somente as próprias transações |
| DELETE | `/api/transactions/{id}` | autenticado: remove somente uma transação própria |
| GET | `/api/audits` | Metadados das 100 interações próprias mais recentes |
| GET | `/api/me/export/full` | Exportação completa em uma única leitura consistente |
| GET | `/api/me/export?page=0` | Exportação paginada. Guarde `X-Export-Snapshot` e envie o cabeçalho nas páginas seguintes |
| GET | `/api/me/erasure-requests/history` | Histórico de pedidos da própria conta |
| GET | `/api/admin/privacy/erasure-requests` | Fila de revisão administrativa |
| GET | `/api/admin/privacy/erasure-requests/{requestId}/history` | Histórico para revisão administrativa |
| POST | `/api/admin/privacy/erasure-requests/{requestId}/claim` | Assumir a revisão de um pedido |
| POST | `/api/admin/privacy/erasure-requests/{requestId}/decision` | Registrar decisão e motivo |
| GET ou POST | `/api/me/erasure-requests` | Consulta ou abertura de pedido de eliminação |
| DELETE | `/api/me/erasure-requests/{requestId}` | Retirada do próprio pedido pendente |
| POST | `/api/admin/privacy/purge-audits` | Expurgo de metadados vencidos por administrador, desativado por padrão |
| GET | `/actuator/health`, `/actuator/health/liveness` e `/actuator/health/readiness` | Sondas públicas de disponibilidade |
| GET | demais endpoints Actuator expostos | `ADMIN`: informações operacionais |

O administrador gerencia credenciais. Consultas de transações, resumos e auditorias usam sempre o titular do token, inclusive quando ele é administrador. A revogação preserva os registros financeiros. A API bloqueia a revogação da própria conta e protege o último administrador ativo. Pedidos de eliminação exigem análise do responsável. A aplicação preserva o histórico financeiro ao receber um pedido.

## Testes

Execute `./mvnw verify` no Linux e no macOS com JDK 17 ou `./mvnw.cmd verify` no PowerShell. A suíte local usa H2 e dispensa o provedor externo. O [fluxo de integração](.github/workflows/ci.yml) roda também o teste de migração com PostgreSQL 17 em uma instância temporária.

Para conferir a confirmação e os limites de criação pelo HTTP local, execute `./mvnw -Dtest=FinancialCommandRegressionTest test`.

## Privacidade

Antes de migrar uma instalação ou usar dados pessoais, consulte o [guia de privacidade, exportação, pedidos de eliminação e revisão do legado](docs/PRIVACIDADE.md).
