# Privacidade no Smart Budget

A API permite consultar e exportar dados da conta autenticada, abrir um pedido de eliminação e acompanhar a análise. **Receber um pedido preserva o histórico financeiro e mantém a conta ativa.** O controlador precisa definir quem recebe, analisa, executa e comunica as decisões.

Este guia descreve o comportamento técnico da versão com a migração V4. Antes de operar com dados pessoais, documente as finalidades, hipóteses legais aplicáveis, destinatários, prazos justificados, exceções e canal de atendimento. Avalie os direitos previstos na [Lei 13.709/2018](https://www.planalto.gov.br/ccivil_03/_ato2015-2018/2018/lei/l13709.htm), em especial os arts. 6º, 7º, 11, 15 a 19, 33, 37 e 46. A implementação isolada não comprova conformidade integral com a LGPD.

## Acesso do titular

Use o token individual no cabeçalho `Authorization` com o esquema `Bearer`. Em acesso remoto, exija HTTPS. O servidor obtém o titular da credencial, inclusive para administradores. Campos extras no corpo JSON são recusados. Parâmetros de consulta como `ownerId` não mudam a conta consultada. As respostas destas rotas usam `Cache-Control: no-store`.

| Operação | Resultado |
|---|---|
| `GET /api/me/export?page=0` | Anexo JSON com perfil, lançamentos, metadados de auditoria, referências de operações idempotentes e pedido aberto |
| `GET /api/me/erasure-requests` | Lista vazia ou um protocolo com `requestId`, `requestedAt` e estado |
| `POST /api/me/erasure-requests` com `{"confirmation":"REQUEST_ERASURE"}` | HTTP 202 e protocolo. Repetir enquanto existir pedido aberto devolve o mesmo protocolo |
| `DELETE /api/me/erasure-requests/{requestId}` | HTTP 204 ao retirar o próprio pedido `PENDING`. Pedido alheio, inexistente ou já em análise retorna 404 |

A página começa em zero. Cada coleção de lançamentos, auditorias e operações traz até 100 registros. Incremente `page` enquanto `hasNext` for verdadeiro. Perfil e pedido aberto se repetem. O valor é uma cadeia decimal com duas casas. Os instantes de lançamento preservam a data e hora local armazenada, sem inventar um fuso. Novos eventos de auditoria usam instantes UTC. O limite dos 100 eventos mais recentes de `GET /api/audits` não se aplica à sequência de páginas da exportação.

Cada página usa uma transação de leitura. Alterações entre páginas podem deslocar registros. Para um extrato consistente de grande volume, coordene uma janela estável ou uma extração supervisionada. Guarde o arquivo cifrado e restrinja acesso. O servidor não cria um arquivo permanente. Clientes e navegadores podem conservar a cópia baixada.

A exportação omite credenciais, hashes, conteúdo legado isolado, registros sem proprietário, cópias de segurança, registros de infraestrutura e dados em terceiros. Para atender a uma solicitação completa, avalie essas fontes separadamente, inclusive registros antigos com vínculo comprovado. Ofereça canal alternativo com verificação proporcional de identidade para perda ou revogação da credencial, correção, oposição e demais direitos. Nunca peça o token para suporte.

## Operação dos pedidos

1. Defina responsável e frequência de triagem antes de abrir o serviço. A fila fica em `privacy_erasure_requests`. A API não envia notificações. Restrinja o acesso operacional e monitore pedidos pendentes e em análise.
2. Reserve o pedido com atualização condicional de `PENDING` para `IN_REVIEW` por `request_id` e `owner_id`, em transação. Prossiga somente se exatamente uma linha mudou. O titular pode ter retirado o pedido. Enquanto estiver em análise, ofereça atendimento pelo canal do controlador.
3. Confira o vínculo e as restrições de conservação por finalidade. Registre a decisão, alcance e justificativa no processo restrito de atendimento. Suspenda o expurgo administrativo se for preciso preservar evidências. Revogar o token bloqueia novas requisições. A rotação pode reativar a conta, por isso restrinja e audite o uso das credenciais administrativas.
4. Para uma eliminação aprovada, interrompa escritas da conta e aguarde requisições em curso. Em cópia descartável, ensaie a ação por UUID verificado e confira as contagens de outras contas. Em execução autorizada, trate as dependências de `financial_idempotency`, `ai_interactions`, `ai_interactions_legacy`, `financial_transactions` e `privacy_erasure_requests` antes de concluir o tratamento de `auth_principals`. Preserve obrigações aplicáveis e pelo menos um administrador operacional. Não use uma exclusão genérica em cascata como processo de decisão.
5. Verifique as ações nos operadores, exportações, réplicas e backups. Comunique o resultado e as razões de eventual conservação ao titular. Encerre a linha da fila por protocolo, titular e estado verificados, mantendo apenas a evidência mínima aprovada em ambiente restrito. A lista vazia indica ausência de pedido em aberto. O resultado final fica no canal de atendimento.

## Retenção e exposição

| Fonte | Dados e controle |
|---|---|
| Identidade e finanças | Identificador, nome de conta, papel, estado, hash do token, instantes, descrições, categorias e valores. Use identificadores sem documentos pessoais. Evite dados sensíveis em campos livres. Sem expiração automática de lançamentos |
| Auditoria ativa | Identificador local do evento, titular, canal, modo, estado e instante. A V4 elimina do esquema ativo os campos de entrada, resposta e erro. Esses metadados continuam vinculados à conta |
| Idempotência | O registro técnico inclui hashes e referência ao recurso, com janela operacional e limpeza próprias descritas no [guia de idempotência](IDEMPOTENCY.md). Trate hashes como dados vinculáveis |
| Texto e áudio | O perfil externo envia instruções de escrita confirmadas ao chat, áudio original à transcrição e frases fixas à síntese. Proteja diretórios temporários e verifique descarte de arquivos multipart. O modo local dispensa o provedor |
| Registros operacionais | O servidor gera o próprio `X-Request-ID` e omite detalhes de requisição e parâmetros SQL na configuração padrão. Revise proxy, banco, observabilidade e coleta de exceções. Desative captura de corpos, cabeçalhos de autorização, chaves, parâmetros e áudio |

### Perfil externo

O campo de auditoria `mode` identifica o assistente ativo. É `openai` quando esse perfil está ativo, inclusive junto de `prod`, e `demo` nos demais casos. A antiga variável `APP_AI_MODE` não altera essa escolha. O modo de uma interação, por si só, não indica se houve transmissão ao provedor.

O evento `SUCCESS` de uma gravação confirmada por texto é obrigatório e participa da mesma transação que o lançamento. Reenvios atendidos por um recibo válido não geram outro sucesso. Prévias e consultas continuam com auditoria própria. Nesses casos, `SUCCESS` indica atendimento da solicitação e não comprova uma alteração no extrato. A aplicação tenta registrar `ERROR` separadamente em caso de falha.

- **Texto.** Consultas como `Mostre meu extrato` e `Qual o saldo?`, prévias e mensagens sem confirmação válida ficam no servidor. O extrato pode incluir descrições e categorias na resposta ao titular. O assistente responde localmente com orientações quando não reconhece o comando.
- **Chat.** Em uma criação confirmada, o servidor monta uma instrução com tipo e valor, por exemplo `CONFIRMAR EXPENSE 10.00`. Para excluir, envia apenas `CONFIRMAR EXCLUSÃO`. As ferramentas de escrita devolvem confirmações genéricas. O chat não recebe o texto original, a transcrição, a categoria, a descrição, o UUID do titular ou do lançamento, o token da conta, a chave de idempotência ou os registros do extrato.
- **Voz.** A transcrição externa recebe o áudio original com nome de arquivo neutro, inclusive se o pedido for uma consulta. O áudio pode conter voz, dados falados e metadados. Evite gravar dados sensíveis. A rota MP3 envia apenas uma orientação fixa à síntese. A [prévia JSON](IDEMPOTENCY.md#voz-e-confirmação-por-texto) dispensa a síntese e informa os dados reconhecidos ao titular autenticado. A resposta omite a transcrição bruta. Proteja o conteúdo financeiro exibido pelo cliente. O canal de voz não cria nem exclui lançamentos e não envia a transcrição ao chat. Uma operação financeira exige confirmação independente por texto. Recibos válidos de voz da versão anterior dispensam nova transcrição.

O [Compose](../compose.yaml) ativa o perfil externo. Antes de habilitá-lo, revise as condições de tratamento, retenção, suboperadores, transferências internacionais e atendimento a titulares. Defina controles de acesso, cifragem, gestão de segredos e resposta a incidentes em toda a infraestrutura.

### Expurgo opcional de auditoria

O padrão `APP_AUDIT_RETENTION_DAYS=0` desativa a operação. Valores não positivos mantêm o bloqueio. Defina dias inteiros positivos somente após aprovar uma política aplicável ao conjunto de contas e conferir o relógio do servidor. Reinicie a aplicação e valide em ambiente isolado. Não há agendamento desse expurgo.

Um administrador envia `POST /api/admin/privacy/purge-audits` com `{"confirmation":"PURGE_EXPIRED_AUDITS"}`. Com a política desativada, recebe HTTP 409. Cada chamada remove até 500 eventos ativos anteriores ao limite calculado em UTC e devolve apenas a contagem `deleted`. Contas com pedido aberto visível na seleção são poupadas. Para bloqueios adicionais, suspenda a operação. Revise os totais antes de repetir. Lançamentos, protocolos, credenciais e acervo legado ficam fora dessa rotina.

## Atualização e legado

1. Pare escritores e valide a restauração do backup em ambiente isolado. Registre contagens por tabela e quantidade sem titular, sem copiar textos para relatórios. Siga o [procedimento para bases sem histórico Flyway](ITEM1_ACCESS_CONTROL.md#migração-sem-atribuir-titular-por-inferência). Uma base já versionada deve seguir a sequência normal.
2. A V2 introduz a titularidade. A V3 cria o controle de idempotência. A [V4](../src/main/resources/db/migration/V4__privacy_controls.sql) renomeia a tabela de auditoria anterior para `ai_interactions_legacy`, inclusive linhas com titular. Cria uma nova `ai_interactions` vazia, com campos restritos e identificadores independentes, e a fila de pedidos. Não há cópia de texto para a nova tabela. Ajuste consumidores de `GET /api/audits` que esperavam `input`, `response`, `error` ou horário sem fuso.
3. Confira a contagem legada contra a auditoria anterior, o isolamento da nova tabela e a preservação de lançamentos e contas. Não relacione eventos por coincidência de identificador entre tabelas. Em caso de divergência, mantenha os escritores parados e retorne à restauração validada. Não execute uma versão antiga da aplicação sobre o esquema novo.
4. A quarentena é lógica. Restrinja a tabela legada no próprio banco com papéis separados de migração e execução. A instalação padrão não separa esses privilégios automaticamente. Proíba inferência de titular por texto livre. Faça inventário, defina responsável e data de revisão e valide descarte ou conservação por finalidade. Inclua antigos arquivos H2, volumes, cópias e operadores nessa revisão.
5. Teste restaurações sem liberar tráfego até reaplicar revogações e decisões de eliminação posteriores ao backup. Controle o acesso e o ciclo de vida das cópias. Uma remoção lógica na aplicação não comprova destruição física em todas as mídias.

## Verificação

Execute `mvn verify` em ambiente de teste. A suíte HTTP usa dados sintéticos e verifica segregação entre contas, paginação, retirada de pedido e autenticação. Os testes de migração cobrem o legado sem titular e a transição de V2 para V4 com titular. O teste PostgreSQL exige uma instância local descartável `smartbudget_ci` e as variáveis de teste do [fluxo de integração](../.github/workflows/ci.yml).
