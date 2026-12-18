# Consultas de gastos

Envie a pergunta em `message` para `POST /api/assistant/text`, com o token individual no cabeçalho `Authorization` no formato `Bearer`. A resposta vem em `answer`. As consultas usam somente lançamentos da conta autenticada, inclusive se a conta for administrativa. O servidor faz a leitura localmente nos dois perfis de texto. O provedor externo não recebe a pergunta, o saldo ou o extrato nessas consultas.

| Pergunta | O que entra na resposta |
|---|---|
| “Últimos gastos” ou “Gastos recentes” | Até 50 despesas, das mais recentes às mais antigas |
| “Gastos recentes página 2” | As próximas 50 despesas da mesma conta |
| “Quanto gastei?” | Soma das despesas de todo o histórico, com esse alcance indicado |
| “Quanto gastei hoje?” ou “Quanto gastei ontem?” | Soma das despesas do dia civil indicado em UTC |
| “Quanto gastei neste mês?” ou “Quanto gastei no mês passado?” | Soma das despesas do mês civil indicado em UTC |
| “Quanto gastei em 29/02/2024?” ou “Quanto gastei em 2024-02-29?” | Despesas do dia indicado |
| “Quanto gastei em 02/2024?” ou “Quanto gastei em 2024-02?” | Despesas do mês indicado |
| “Mostre meu extrato” | Receitas e despesas na mesma lista |
| “Qual é o meu saldo?” | Receitas, despesas, saldo e quantidade de lançamentos do histórico completo |

## Como continuar a consulta

A lista de gastos começa na página 1 no texto. O banco filtra o titular e o tipo `EXPENSE` antes de paginar. Receitas não ocupam vagas na lista. Em caso de empate em `occurredAt`, o maior identificador vem primeiro. Quando há mais despesas, a resposta traz a pergunta para solicitar a próxima página. Se a página estiver vazia, a resposta informa qual página foi consultada.

O extrato geral por HTTP continua em `GET /api/transactions?page=0&size=50`. Essa rota começa em zero e inclui os dois tipos de lançamento. O resumo geral permanece em `GET /api/transactions/summary`. Inclusões e exclusões entre consultas podem deslocar itens de uma página para outra.

## Como conferir os totais

O banco soma despesas de todas as páginas pelo instante de ocorrência. O período inclui a meia-noite do primeiro dia e termina antes da meia-noite seguinte ao último dia. Em fevereiro de 2024, uma despesa em 29/02 às 23h59min59s pertence a fevereiro. Uma despesa em 01/03 à meia-noite já pertence a março. A resposta informa as datas e o fuso UTC. Para um período sem despesas, o total é zero.

Os horários novos usam UTC. A aplicação conserva os registros antigos gravados sem informação de fuso e compara os horários como armazenados. Confirme o fuso de origem antes de conciliar dados legados próximos à virada do dia.

Para filtros ainda sem suporte, como “Quanto gastei com mercado?” ou “Extrato de ontem”, o servidor pede outra formulação. Datas inválidas, intervalos livres e períodos ambíguos também pedem esclarecimento. Para consultar uma despesa por período, informe um único dia ou mês com o ano completo.

As perguntas de consulta preservam o extrato. Criar ou excluir um lançamento por texto continua sujeito às [regras de confirmação e reenvio](IDEMPOTENCY.md).
