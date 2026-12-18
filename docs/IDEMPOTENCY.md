# Repetir uma operação financeira com segurança

Se a conexão cair depois do envio, a transação pode já ter sido gravada. Use o cabeçalho opcional `Idempotency-Key` desde a primeira tentativa. A proteção vale para a mesma conta e operação durante 24 horas, contadas a partir da gravação. Reenvios não prorrogam o prazo.

1. Gere um UUID aleatório para cada intenção de compra, receita ou exclusão. Guarde a chave no cliente antes de enviar.
2. Se a resposta se perder, repita a mesma requisição com a chave original. Mantenha o mesmo titular, a rota e o conteúdo.
3. Use outra chave para uma nova compra, ainda que o valor e a descrição sejam iguais. Após 24 horas, consulte o extrato antes de repetir.

Cada chamada continua exigindo autenticação e as confirmações normais do assistente. A rotação do token preserva o UUID do titular. Duas contas podem usar a mesma chave sem compartilhar resultados. O servidor aceita uma única chave de 1 a 128 caracteres, com letras ASCII, números e os sinais `.`, `_`, `~`, `:` e `-`. Evite dados pessoais, números de cartão, tokens e chaves previsíveis.

## Exemplo em PowerShell

Use a conta de teste e as variáveis `$api` e `$userHeaders` do [guia inicial](../README.md). O exemplo envia a mesma confirmação duas vezes ao assistente local. Ao final, o total de lançamentos deve ter aumentado em apenas um.

```powershell
$retryHeaders = $userHeaders.Clone()
$retryHeaders['Idempotency-Key'] = [guid]::NewGuid().ToString()
$commandBody = @{ message = 'Confirmar despesa de 25,90' } | ConvertTo-Json
$before = Invoke-RestMethod -Uri "$api/transactions/summary" -Headers $userHeaders

1..2 | ForEach-Object {
  Invoke-RestMethod -Method Post -Uri "$api/assistant/text" -Headers $retryHeaders `
    -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($commandBody))
}

$after = Invoke-RestMethod -Uri "$api/transactions/summary" -Headers $userHeaders
$after.transactionCount - $before.transactionCount
```

## Contrato por operação

| Operação | Conteúdo comparado | Resultado ao repetir uma gravação |
|---|---|---|
| `POST /api/transactions` | Tipo convertido para o domínio, valor numérico antes do arredondamento, descrição e categoria recebidas | HTTP 201 e a mesma transação, com o UUID e a data originais |
| `DELETE /api/transactions/{id}` | UUID da transação | HTTP 204, inclusive quando a primeira chamada já a removeu |
| `POST /api/assistant/text` | Texto exato de `message` | HTTP 200 e confirmação da operação anterior |

Os três escopos de escrita são independentes. **Não troque de rota ao repetir uma chamada.** Um pedido por texto seguido de outro pela rota direta pode criar dois lançamentos. Para o valor numérico da criação direta, `10` e `10.00` são equivalentes. No texto do assistente, qualquer mudança de grafia ou espaço altera o conteúdo.

- Sem o cabeçalho, cada requisição segue o fluxo normal e pode produzir uma nova gravação.
- Uma chave inválida retorna HTTP 400. Um conteúdo diferente para uma chave em vigor retorna HTTP 409.
- Se a transação criada tiver sido excluída, a repetição da criação retorna HTTP 410. Ela permanece excluída. Uma tentativa de exclusão sem operação anterior para aquela chave segue a regra normal de busca pelo proprietário e pode retornar HTTP 404.
- Prévias, consultas, validações recusadas e falhas antes do commit não reservam a chave. Uma falha depois do commit preserva a proteção.
- A garantia abrange o efeito financeiro. Pedidos simultâneos podem acionar o provedor mais de uma vez. O texto da confirmação e os identificadores de requisição podem variar.

## Voz e confirmação por texto

As duas rotas de voz do perfil `openai` recebem o campo multipart `audio` com autenticação e devolvem `X-Assistant-Read-Only: true`. **Nenhuma transcrição altera o extrato**, mesmo quando contém uma confirmação explícita. Repetir o mesmo arquivo pode produzir interpretações distintas.

- `POST /api/assistant/voice` devolve um MP3 com orientações gerais.
- `POST /api/assistant/voice/preview` devolve a sugestão em JSON, sem síntese. Em `action=CREATE`, confira `type`, `amount` e `category`. Em `action=DELETE`, confira `transactionId` no extrato. O UUID vem da fala e a prévia não verifica se ele existe. `action=NONE` indica ausência de sugestão reconhecida.

Se decidir prosseguir, envie uma requisição separada a `POST /api/assistant/text`, usando uma nova chave de operação. Exemplos de mensagem são `CONFIRMAR despesa de 10,00 na categoria MERCADO` e `CONFIRMAR excluir <UUID>`. Substitua o marcador pelo identificador conferido. O servidor valida essa mensagem por inteiro. A prévia não fica armazenada e não autoriza uma confirmação abreviada.

O áudio não reserva chaves. Os dois recursos de voz reconhecem recibos de versões anteriores durante a validade restante. O mesmo arquivo com a mesma chave recebe orientação para conferir o extrato e a prévia indica `PREVIOUS`, sem nova transcrição. Conteúdo divergente e criação anterior já excluída seguem as regras de HTTP 409 e 410 acima.

## Persistência e concorrência

A migração V3 cria `financial_idempotency`. A chave primária combina o UUID do titular, a operação e o hash da chave. A tabela também guarda um resumo SHA-256 do conteúdo vinculado à chave, o UUID do lançamento, um indicador de exclusão e a expiração. A tabela não contém o texto do comando, o áudio, o token, a chave original nem uma cópia do lançamento.

O servidor consulta o resultado antes de repetir uma chamada ao assistente. Ao executar uma alteração com chave, bloqueia a linha do titular no banco e verifica o resultado novamente. A alteração e a referência ao resultado participam da mesma transação. Assim, duas instâncias da API que compartilham o banco não podem confirmar a mesma operação duas vezes nessa janela. O bloqueio não abrange transcrição, conversa ou síntese de voz.

Nas criações e exclusões confirmadas por texto, o lançamento, o evento de auditoria `SUCCESS` e o recibo opcional participam da mesma transação. Uma falha ao salvar esse evento desfaz a alteração financeira, inclusive sem chave. Uma repetição atendida pelo recibo reaproveita o sucesso original. Se o provedor interromper a resposta após a gravação, o assistente usa a confirmação local. Uma resposta perdida no transporte ainda exige a chave para reenvio seguro.

Com ou sem chave, a aplicação verifica a conta ativa e a credencial original dentro da transação de escrita. Se a revogação ou troca do token tiver sido concluída enquanto o assistente aguardava uma resposta, a operação pendente não cria nem exclui lançamentos. Se a gravação já tiver bloqueado a conta, a operação administrativa aguarda o término dessa transação. Confira o extrato antes de iniciar outro pedido com a nova credencial.

Registros expirados deixam de proteger o reenvio imediatamente. A API remove a linha expirada durante o próximo uso da chave e realiza uma limpeza geral a cada hora enquanto estiver em execução. A limpeza preserva o extrato. Excluir o titular no banco remove as referências de idempotência por chave estrangeira. Revogar uma credencial não exclui o titular.

Ao reprocessar uma gravação, o serviço bloqueia o recibo existente antes de conferir a expiração. A rotina de limpeza precisa aguardar o fim dessa transação para remover a mesma linha.

O prazo de 24 horas começa quando o servidor registra o resultado da operação. O tempo na fila pelo bloqueio da conta não reduz esse prazo. No PostgreSQL, todas as instâncias consultam o relógio do banco após o bloqueio e no momento de gravar o recibo. No H2 local, o banco e a aplicação compartilham o relógio da máquina.

Para verificar concorrência, erros, reenvio e expiração com H2 e um provedor simulado, execute `./mvnw -Dtest=FinancialIdempotencyTest,ExternalAssistantHttpTest test`. O teste `PostgresMigrationTest` também verifica o vencimento e a reutilização da chave em uma transação que já estava aberta.
