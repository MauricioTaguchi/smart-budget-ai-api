# Privacidade no Smart Budget

A API permite consultar e exportar dados da conta autenticada, abrir um pedido de eliminação e acompanhar a análise. **Receber um pedido preserva o histórico financeiro e mantém a conta ativa.** O controlador precisa definir quem recebe, analisa, executa e comunica as decisões.

Este guia descreve o comportamento técnico da versão com a migração V5. Antes de operar com dados pessoais, documente as finalidades, hipóteses legais aplicáveis, destinatários, prazos justificados, exceções e canal de atendimento. Avalie os direitos previstos na [Lei 13.709/2018](https://www.planalto.gov.br/ccivil_03/_ato2015-2018/2018/lei/l13709.htm), em especial os arts. 6º, 7º, 11, 15 a 19, 33, 37 e 46. A implementação isolada não comprova conformidade integral com a LGPD.

## Acesso do titular

Use o token individual no cabeçalho `Authorization` com o esquema `Bearer`. Em acesso remoto, exija HTTPS. O servidor obtém o titular da credencial, inclusive para administradores. Campos extras no corpo JSON são recusados. Parâmetros de consulta como `ownerId` não mudam a conta consultada. As respostas destas rotas usam `Cache-Control: no-store`.

| Operação | Resultado |
|---|---|
| `GET /api/me/export/full` | Anexo JSON completo em uma única transação de leitura |
| `GET /api/me/export?page=0` | Primeira página e cabeçalho `X-Export-Snapshot` para continuar |
| `GET /api/me/erasure-requests/history?page=0` | Protocolos próprios, estados, instantes, versões e motivos, sem identificar revisores |
| `GET /api/me/erasure-requests` | Lista vazia ou um protocolo com `requestId`, `requestedAt` e estado |
| `POST /api/me/erasure-requests` com `{"confirmation":"REQUEST_ERASURE"}` | HTTP 202 e protocolo. Repetir enquanto existir pedido aberto devolve o mesmo protocolo |
| `DELETE /api/me/erasure-requests/{requestId}` | HTTP 204 ao retirar o próprio pedido `PENDING`. Pedido alheio, inexistente ou já em análise retorna 404 |

### Exportação consistente

Para obter todos os dados em uma única chamada, use `GET /api/me/export/full`. O servidor lê um retrato consistente do banco em blocos de até 100 linhas, com ordenação determinística, e transmite o JSON diretamente ao cliente. Confira se a transferência terminou, o JSON é válido e o último campo é `"complete":true`. Descarte o arquivo parcial em caso de interrupção e recomece. Uma conexão lenta pode manter a transação de leitura aberta até o fim da transferência. Use um destino protegido, com espaço disponível e tempo limite adequado.

O arquivo inclui `account`, `transactions`, `audits`, `operations`, `erasureRequests`, `erasureHistory` e `auditHolds`. O valor do lançamento é uma cadeia decimal com duas casas. Datas de lançamentos preservam o valor armazenado. Os lançamentos novos usam UTC. Eventos de auditoria e decisões usam instantes UTC. A exportação inclui auditorias além dos 100 eventos mais recentes exibidos por `GET /api/audits`.

Para clientes paginados, cada página inclui até 100 entradas de cada coleção. O perfil e o pedido aberto se repetem. A API calcula o SHA-256 do JSON completo de cada leitura, sem guardar o arquivo ou a sessão. **Para grandes volumes, prefira o arquivo completo** porque a verificação de cada página percorre novamente todos os dados.

1. Comece em `GET /api/me/export?page=0` sem cabeçalho de continuação e guarde o valor de `X-Export-Snapshot` da resposta.
2. Enquanto `hasNext` for verdadeiro, incremente `page` em uma unidade e envie o mesmo `X-Export-Snapshot` como cabeçalho de requisição. Continue usando a credencial do titular. O identificador da exportação não autentica o cliente.
3. Em página posterior, faltar o cabeçalho resulta em HTTP 428. Formato inválido retorna 400. Se a representação mudar, inclusive por exclusão de uma linha, o servidor devolve 409 antes de entregar a página. Descarte os fragmentos e recomece pela página zero. Não concatene páginas de leituras diferentes.

Guarde a cópia cifrada e restrinja o acesso. Clientes e navegadores podem conservar o arquivo. Evite registrar o cabeçalho de continuação, que permite correlacionar leituras idênticas.

A exportação omite credenciais, hashes, conteúdo legado isolado, registros sem proprietário, cópias de segurança, registros de infraestrutura e dados em terceiros. Para atender a uma solicitação completa, avalie essas fontes separadamente, inclusive registros antigos com vínculo comprovado. Ofereça canal alternativo com verificação proporcional de identidade para perda ou revogação da credencial, correção, oposição e demais direitos. Nunca peça o token para suporte.

## Operação dos pedidos

O titular pode consultar o histórico mesmo depois de retirar um pedido ou receber uma decisão. Cada evento inclui `requestId`, `status`, `reasonCode`, `recordedAt` e `version`. As listas de histórico e a fila usam `page` a partir de zero, `hasNext` e `items` com até 100 registros. A fila é operacional e pode mudar durante a consulta. Confira a versão de cada protocolo ao agir.

As rotas administrativas exigem papel `ADMIN` e usam o prefixo `/api/admin/privacy/erasure-requests`. O servidor identifica o operador pela credencial ativa. A fila não inclui descrições financeiras, tokens nem conteúdo antigo.

| Ação | Requisição relativa ao prefixo | Efeito |
|---|---|---|
| Triar | `GET ?page=0` | Lista protocolos abertos com `ownerId`, `requestedAt`, `status`, `reviewerId` e `version` |
| Assumir | `POST /{requestId}/claim` com `{"confirmation":"CLAIM_REVIEW","expectedVersion":0}` | Passa a `IN_REVIEW`, registra o revisor e incrementa a versão |
| Decidir | `POST /{requestId}/decision` com `{"confirmation":"RECORD_DECISION","expectedVersion":1,"decision":"APPROVED","reasonCode":"NO_RETENTION_REQUIRED"}` | Registra o resultado e remove somente o item da fila ativa |
| Conferir | `GET /{requestId}/history?page=0` | Lista eventos em ordem de versão, inclusive `ownerId` e `actorId` quando conhecido |

Os números nos exemplos são ilustrativos. Use a versão atual como inteiro JSON não negativo. Dados inválidos e confirmações incorretas retornam HTTP 400. Um administrador não pode assumir ou decidir o próprio pedido. Só o revisor responsável pode decidir. O servidor recusa essas violações com HTTP 403. Uma versão desatualizada, um pedido já atribuído a revisor ativo ou uma decisão sem reserva válida retornam 409. Pedido ausente da fila retorna 404. Se a resposta se perder, consulte o histórico antes de repetir. Outro administrador pode assumir a análise se o responsável perder o acesso ou se a migração não encontrou revisor conhecido.

A abertura registra `PENDING` com motivo `REQUESTED_BY_HOLDER`. A retirada registra `WITHDRAWN` com `WITHDRAWN_BY_HOLDER`. A reserva registra `IN_REVIEW` com `CLAIMED`. O sistema aceita aprovação com `NO_RETENTION_REQUIRED` e negativa `DENIED` com `LEGAL_OBLIGATION`, `ACTIVE_DISPUTE` ou `IDENTITY_NOT_VERIFIED`. Documente a análise e a fundamentação específica no processo restrito de atendimento. A API não inclui texto livre nessa trilha.

**A aprovação registra a decisão. A execução da eliminação continua manual.** Defina responsável pela triagem e comunicação, pois a API não envia notificações. Em execução autorizada, interrompa escritas da conta, aguarde as chamadas em curso e confira os UUIDs. A revogação impede novas chamadas e a rotação pode reativar a conta. Preserve obrigações aplicáveis e ao menos um administrador operacional.

Ensaie o procedimento em cópia descartável. Trate lançamentos, idempotência, auditoria, legado, pedidos, eventos da revisão, bloqueios e vínculos da conta como titular ou revisor. Confira as demais contas, operadores, exportações, réplicas e backups. Comunique ao titular o resultado efetivo e os motivos de conservação. A ausência de item na fila não comprova destruição física dos dados.

## Retenção e exposição

| Fonte | Dados e controle |
|---|---|
| Identidade e finanças | Identificador, nome de conta, papel, estado, hash do token, instantes, descrições, categorias e valores. Use identificadores sem documentos pessoais. Evite dados sensíveis em campos livres. Sem expiração automática de lançamentos |
| Auditoria ativa | Identificador local do evento, titular, canal, modo, estado e instante. A V4 elimina do esquema ativo os campos de entrada, resposta e erro. Esses metadados continuam vinculados à conta |
| Revisão | A fila mantém o pedido aberto. A trilha conserva protocolo, titular, ator, versão, decisão, motivo e instante. Defina prazo de revisão e retenção justificado. O expurgo de auditorias não apaga esses registros |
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

Um administrador envia `POST /api/admin/privacy/purge-audits` com `{"confirmation":"PURGE_EXPIRED_AUDITS"}`. Com a política desativada, recebe HTTP 409. Cada chamada remove até 500 eventos ativos anteriores ao limite calculado em UTC e devolve apenas a contagem `deleted`. Contas com pedido aberto ou com bloqueio em `privacy_audit_holds` são poupadas. Mudanças na fila e o expurgo usam a mesma linha de bloqueio dentro da transação. A aprovação ou uma negativa por obrigação legal ou litígio cria um bloqueio no mesmo ato que encerra a análise. Uma negativa por identidade não verificada preserva bloqueios existentes. A proteção se aplica ao expurgo de auditorias. Os prazos de idempotência continuam independentes. Revise os totais antes de repetir. Lançamentos, protocolos, credenciais e acervo legado ficam fora dessa rotina.

**Liberação supervisionada.** A API não libera esses bloqueios automaticamente. Defina uma data de revisão e um responsável por protocolo. Após concluir a execução autorizada ou comprovar o fim da obrigação de retenção, registre a autorização e a evidência mínima no processo restrito. Em transação administrativa supervisionada, bloqueie a linha `id=1` de `privacy_review_lock` com `FOR UPDATE`. Verifique o titular, o protocolo, o último evento e os demais impedimentos. Remova somente o bloqueio correspondente a esse titular e protocolo e confirme uma única linha afetada. Em caso de divergência, desfaça a transação e mantenha o expurgo suspenso. Preserve outros bloqueios e documente o responsável e o instante da liberação.

## Atualização e legado

1. Pare escritores e valide a restauração do backup em ambiente isolado. Registre contagens por tabela e quantidade sem titular, sem copiar textos para relatórios. Siga o [procedimento para bases sem histórico Flyway](ITEM1_ACCESS_CONTROL.md#migração-sem-atribuir-titular-por-inferência). Uma base já versionada deve seguir a sequência normal.
2. A V2 introduz a titularidade. A V3 cria o controle de idempotência. A [V4](../src/main/resources/db/migration/V4__privacy_controls.sql) renomeia a tabela de auditoria anterior para `ai_interactions_legacy`, inclusive linhas com titular. Cria uma nova `ai_interactions` vazia, com campos restritos e identificadores independentes, e a fila de pedidos. Não há cópia de texto para a nova tabela. Ajuste consumidores de `GET /api/audits` que esperavam `input`, `response`, `error` ou horário sem fuso.
3. A [V5](../src/main/resources/db/migration/V5__erasure_review.sql) preserva pedidos abertos, protocolos, titulares, instantes de abertura e estados da V4. Cada registro anterior recebe versão zero e um evento `LEGACY_IMPORT` com a hora da observação durante a migração. O ator e o revisor antigos são desconhecidos. Um administrador independente deve assumir a análise antes de decidir. Confira o número de eventos importados e as linhas da fila antes de abrir o tráfego. Em nova inicialização, o Flyway valida o histórico sem repetir a importação.
4. Confira a contagem legada contra a auditoria anterior, o isolamento da nova tabela e a preservação de lançamentos e contas. Não relacione eventos por coincidência de identificador entre tabelas. Em caso de divergência, mantenha os escritores parados e retorne à restauração validada. Não execute uma versão antiga da aplicação sobre o esquema novo.
5. A quarentena é lógica. Restrinja a tabela legada no próprio banco com papéis separados de migração e execução. A instalação padrão não separa esses privilégios automaticamente. Proíba inferência de titular por texto livre. Faça inventário, defina responsável e data de revisão e valide descarte ou conservação por finalidade. Inclua antigos arquivos H2, volumes, cópias e operadores nessa revisão.
6. Teste restaurações sem liberar tráfego até reaplicar revogações e decisões de eliminação posteriores ao backup. Controle o acesso e o ciclo de vida das cópias. Uma remoção lógica na aplicação não comprova destruição física em todas as mídias.

## Verificação

Execute `mvn verify` em ambiente de teste. A suíte HTTP usa dados sintéticos e verifica segregação entre contas, paginação, retirada de pedido e autenticação. Os testes de migração cobrem o legado sem titular e as atualizações desde V2 e V4, inclusive com pedidos em análise. `PrivacyHttpTest` verifica o recomeço da paginação, leitura durante exclusão, disputa de revisão, decisões concorrentes e retenção. O teste PostgreSQL exige uma instância local descartável `smartbudget_ci` e as variáveis de teste do [fluxo de integração](../.github/workflows/ci.yml).
