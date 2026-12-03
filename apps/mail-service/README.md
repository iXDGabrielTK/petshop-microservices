# 📨 Mail Service (Consumidor Assíncrono de Notificações)

O **Mail Service** é o microsserviço responsável pelo processamento assíncrono e disparo de e-mails transacionais (Recuperação de Senha, Alertas de Estoque Baixo).

* **Porta Padrão:** `8082`
* **Stack:** Java 21, Spring Boot 3.4.1, Spring AMQP (RabbitMQ), JavaMailSender (Mailtrap / SMTP), JPA / Hibernate (`processed_events`).

---

## ⚡ Destaques de Engenharia & Pendências de Produção

* **Idempotent Consumer:** Deduplicação no nível de banco via tabela `processed_events` baseada no `eventId` da mensagem.
* **Schema Evolution:** Suporte estrutural a versionamento (`v1`, `v2`).
* **Resiliência e DLQs:** Ambas as filas (`auth.v1.password-reset.send-email` e `inventory.v1.low-stock.send-email`) possuem Dead Letter Queues dedicadas (`auth.v1.password-reset.send-email.dlq` em `auth.v1.events.dlx` e `inventory.v1.low-stock.send-email.dlq` em `inventory.v1.events.dlx`). O `EmailConsumer` valida obrigatoriedade e integridade dos campos (`eventId`, `email`, `token`, `nomeProduto`, `estoqueAtual`) e rejeita payloads inválidos ou erros fatais diretamente à DLQ (`AmqpRejectAndDontRequeueException` / `MyFatalExceptionStrategy`), sem política de retry limitado configurada no listener (falhas transitórias podem ser reenfileiradas pelo container).
* **Sanitização e Privacidade de Logs:** Remoção de caracteres de controle (`[\r\n\p{Cntrl}]+`) em assunto, corpo e logs (inclusive `eventId`) e mascaramento de destinatários nos logs (inclusive endereços com um único caractere antes do `@`, exibidos como `***@dominio`).

> [!WARNING]
> **Aviso de Governança (Stub V2 em Produção):** O processamento de mensagens versão `v2` em `EmailConsumer.java` está atualmente implementado como um **stub** que executa o fallback silencioso para a lógica `V1` com um log de advertência.
> 
> **Item de Acompanhamento (Tracking Item):**
> * **`[DEBT-MAIL-001]`**: Implementar métodos dedicados `processarResetSenhaV2` e `processarEstoqueV2` antes de habilitar publicadores em versão 2 no broker.

---

## 🛠️ Variáveis de Ambiente e Hardening

```properties
server.port=8082
spring.rabbitmq.host=${RABBITMQ_HOST:localhost}
# Obrigatórias (sem fallback guest)
spring.rabbitmq.username=${RABBITMQ_DEFAULT_USER}
spring.rabbitmq.password=${RABBITMQ_DEFAULT_PASS}
springdoc.api-docs.enabled=${SPRINGDOC_ENABLED:false}
springdoc.swagger-ui.enabled=${SPRINGDOC_ENABLED:false}
management.endpoint.health.show-details=${MANAGEMENT_HEALTH_SHOW_DETAILS:when-authorized}
spring.jpa.show-sql=${SPRING_JPA_SHOW_SQL:false}
```

---

## 📖 Documentação Detalhada

* 📑 **[Visão Geral da Arquitetura](../../docs/architecture/system-overview.md)**
* 📑 **[ADR-0008: Consumidor Idempotente e Evolução de Schemas](../../docs/adr/0008-distributed-idempotent-consumer-and-schema-evolution.md)**
