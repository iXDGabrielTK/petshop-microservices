# DEBT-ARCH-007 — Confiabilidade do envio de e-mails

O `mail-service` passará a limitar retentativas, limitar esperas SMTP e observar o processamento de dois eventos: reset de senha e estoque baixo. A [ADR-0014](../../adr/0014-mail-delivery-and-deduplication.md) registra a decisão de tentar o envio antes de gravar a marca de processamento e aceitar a possibilidade de duplicatas.

## Roadmap

| Etapa | Entrega planejada | Dependência | Status |
| --- | --- | --- | --- |
| [E1 — Retry e DLQ](E1.md) | Três tentativas por entrega para falhas recuperáveis, rejeição terminal com dead-letter e regressão nas duas filas | Topologia atual | Concluída |
| [E2 — SMTP e configuração](E2.md) | Timeouts de conexão, leitura e escrita, remetente configurável e texto de validade coerente com Auth | E1 para ensaiar falhas reais no fluxo completo | Concluída |
| [E3 — Fronteiras transacionais](E3.md) | Porta interna de envio, SMTP fora da transação, inserção idempotente pós-envio e testes de falhas e concorrência | E1 e E2 | Pendente |
| [E4 — Observabilidade e recuperação](E4.md) | Métricas, regras de alerta no Prometheus e procedimentos distintos por DLQ | E1 a E3 | Pendente |

## Estado observado e decisões

| Achado | Decisão e etapa |
| --- | --- |
| **F1.** As duas filas têm DLX e DLQ. Falhas reentregáveis carecem de orçamento de retry no consumidor. | **Q1.** Até três tentativas totais por entrega para falhas elegíveis, com backoff. Falhas terminais seguem à DLQ sem requeue. E1. |
| **F2.** O cliente SMTP carece de timeouts explícitos e os fluxos não configuram o cabeçalho From. | **Q2.** Configurar esperas finitas de conexão, leitura e escrita e usar um remetente aprovado. E2. |
| **F3.** O texto do reset informa uma hora. O Auth determina 30 minutos da emissão ou atualização do token. | **Q3.** Informar 30 minutos a partir da solicitação. O Auth segue autoridade sobre validade, substituição e uso do token. E2. |
| **F4.** O listener lê e grava a marca em uma transação que abrange o SMTP. Uma corrida ou falha após SMTP pode repetir o envio. | **Q4.** Ler a marca, tentar SMTP fora da transação e inserir depois com conflito absorvido pela PK existente. Preservar a possibilidade de tentar novamente quando a marca falta. E3. |
| **F5.** A identificação e a recuperação de incidentes exigem distinguir falhas, duplicatas suprimidas e conflitos observados após envio. | **Q5.** Instrumentar os resultados locais com cardinalidade baixa, verificar fonte de profundidade por fila e estabelecer procedimentos de DLQ com decisão humana. E4. |

## Fronteiras e recuperabilidade

- O Auth publica reset diretamente e o inventário publica estoque baixo via outbox. A confirmação ao publicador diz respeito ao broker. O ACK do consumidor diz respeito ao processamento da entrega. A aceitação pelo SMTP ainda pode preceder uma falha do consumidor e não comprova entrega na caixa.
- Preservar corpos, versões, fallbacks, exchanges, bindings e as filas `auth.v1.password-reset.send-email` e `inventory.v1.low-stock.send-email`, com suas respectivas filas `.dlq`.
- A identidade é o `eventId` do payload, global na PK de `processed_events`. Preservar essa chave em toda reentrega ou replay autorizado, independentemente do identificador da outbox ou dos headers AMQP.
- As etapas reutilizam a tabela e as linhas existentes. Adoção de Flyway, índices adicionais e política de expurgo ficam em débitos próprios. Templates de e-mail e outbox no Auth ficam fora deste plano.
- No reset, repetir a mensagem repete o mesmo link. Uma mensagem antiga na DLQ deve motivar nova solicitação ao Auth quando faltar confirmação autoritativa da validade ou do uso do token.
- Em estoque, o evento nasce do cruzamento do limiar. A perda silenciosa pode deixar a equipe sem aviso até outro cruzamento. Antes de reaplicar a mensagem, confirmar se a condição e a notificação ainda são pertinentes.
- Um rollback da aplicação pode preservar filas, mensagens e marcas. Acompanhar a redução de capacidade de retry e observabilidade durante o rollback, sem apagar filas nem marcas. Não habilitar replay em lote durante a recuperação.

## Referências

- [ADR-0004 — Outbox de inventário e limites por consumidor](../../adr/0004-transactional-outbox-with-skip-locked.md)
- [ADR-0008 — Deduplicação no consumidor e evolução de mensagens](../../adr/0008-distributed-idempotent-consumer-and-schema-evolution.md)
- [ADR-0013 — Surefire e Failsafe](../../adr/0013-surefire-failsafe-test-lifecycle.md)
- [ADR-0014 — Política de entrega e deduplicação do Mail](../../adr/0014-mail-delivery-and-deduplication.md)
- [EmailConsumer](../../../apps/mail-service/src/main/java/mail/service/EmailConsumer.java)
- [Configuração das filas do Mail](../../../apps/mail-service/src/main/java/mail/config/RabbitMQConfig.java)
