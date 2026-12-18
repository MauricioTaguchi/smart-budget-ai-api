# Smart Budget · Referência HTTP

O [contrato OpenAPI 3.0.3](openapi.json) descreve 29 operações, os dados exigidos e as respostas de sucesso e erro. A porta padrão da aplicação é 8080. O visualizador roda separadamente e dispensa banco de dados, aplicação e credenciais.

## Abrir o Swagger UI local

Na raiz do repositório, use Python 3.10 ou mais recente. Na primeira execução, baixe o pacote público do visualizador.

```sh
python3 -B docs/api/serve.py --download
```

Abra [http://127.0.0.1:8902/](http://127.0.0.1:8902/). Use a busca para filtrar por grupo e expanda uma operação para ver os parâmetros, o exemplo e o esquema. A página é somente leitura. O envio de requisições, a entrada de credenciais e a validação remota estão desativados. Encerre com Ctrl+C.

O script baixa `swagger-ui-dist@5.36.0` de `registry.npmjs.org`, confere o SHA-512 e guarda o pacote em `~/.cache/swagger-ui-dist/swagger-ui-dist-5.36.0.tgz`. Ele lê apenas o CSS e o JavaScript do pacote, sem instalar dependências ou executar scripts de instalação. Em uma máquina sem rede, copie esse arquivo de uma instalação verificada para o mesmo caminho. O script confere o hash novamente a cada execução.

```sh
python3 -B docs/api/serve.py
```

Use `--port 0` para escolher uma porta livre e abra o endereço impresso. Apenas a interface de loopback IPv4 recebe conexões. O servidor expõe o contrato e os recursos do visualizador, sem acesso ao restante do repositório.

## Interpretar o contrato

Apenas as três sondas de saúde são públicas. As demais operações exigem uma credencial individual no cabeçalho `Authorization` com o esquema Bearer. `x-required-role: ADMIN` identifica operações administrativas. Nunca cole um token real em documentação ou validadores públicos. Os exemplos usam dados fictícios.

O limite padrão é de 300 requisições de negócio por conta e instância em cada janela de 60 segundos. Em 429, aguarde os segundos indicados por `Retry-After`. As rotas de monitoramento ficam fora dessa cota.

### Exemplo de lançamento

Corpo JSON de `POST /api/transactions` em ambiente descartável. Envie um identificador de operação em `Idempotency-Key` desde a primeira tentativa.

```json
{
  "type": "EXPENSE",
  "amount": 89.90,
  "description": "Compra de exemplo",
  "category": "ALIMENTACAO"
}
```

A primeira criação retorna 201. A repetição mantém o código 201, o UUID e a data originais durante as 24 horas de validade do recibo. A chave cobre apenas a operação original. Se o lançamento já tiver sido excluído, a repetição retorna 410. Reutilizar a chave com dados diferentes resulta em 409. Confira o resultado em `GET /api/transactions?page=0&size=50` e avance enquanto `X-Has-Next` for `true`.

### Exportação e revisão

Para baixar tudo de uma vez, use `GET /api/me/export/full` e confira se o documento termina com `complete` igual a `true`. Para paginar, comece em `GET /api/me/export?page=0`. Repita o valor de `X-Export-Snapshot` da primeira resposta em todas as páginas seguintes. Ausência do cabeçalho a partir da página 1 resulta em 428. Em 409, descarte as páginas e reinicie.

A solicitação de eliminação exige `{"confirmation":"REQUEST_ERASURE"}`. Consulte os eventos em `GET /api/me/erasure-requests/history`. O titular pode retirar um pedido pendente. Um administrador diferente do titular assume a revisão e decide com a versão atual. A decisão encerra o pedido sem executar uma eliminação automática.

### Texto e voz

Para uma consulta local, use `POST /api/assistant/text` com `{"message":"Qual é meu saldo?"}`. O texto pode efetuar uma gravação quando houver confirmação explícita. As duas rotas de voz são somente leitura e dependem de um provedor de transcrição. Use áudio fictício em testes autorizados. As cotas padrão por conta e instância permitem 30 chamadas ao assistente por janela, das quais até 10 podem usar voz.

[Política de repetição](../IDEMPOTENCY.md) · [Controle de acesso](../ITEM1_ACCESS_CONTROL.md) · [Privacidade](../PRIVACIDADE.md)

## Verificação offline

```sh
python3 -B scripts/check_openapi.py
```

O teste compara métodos e caminhos literais dos controladores com a especificação, inclui as seis operações de monitoramento e confere referências internas, segurança documentada, parâmetros de caminho, respostas e identificadores. Ele não inicia a aplicação. Ao mudar uma rota, atualize os exemplos e os testes HTTP do projeto, que verificam a execução real.
