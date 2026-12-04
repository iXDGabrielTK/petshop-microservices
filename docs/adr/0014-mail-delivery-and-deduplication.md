# ADR-0014: Política de entrega e deduplicação de e-mails

* **Status:** Aceito para implementação no DEBT-ARCH-007
* **Data:** 2026-12-03
* **Autores:** Equipe de Engenharia
* **Bounded Contexts Afetados:** Mail como consumidor, Auth e Inventory como produtores
* **Serviços:** `mail-service`

---

## 1. Contexto e Problema (Context & Problem Statement)

O consumidor consulta `processed_events` antes de enviar por SMTP e grava a marca após o retorno do envio. A leitura, a chamada SMTP e a gravação ocorrem no escopo transacional do listener. Entregas concorrentes podem observar ausência da mesma chave. Se o SMTP aceitar a mensagem e o banco falhar antes do commit, uma tentativa posterior pode enviar novamente. A tabela identifica eventos pelo `eventId` do payload, inclusive entre tipos.

O Auth publica reset diretamente. O estoque baixo é publicado via outbox quando o nível cruza o limiar. Os dois consumidores têm DLQ e carecem de retry limitado para as falhas elegíveis.

---

## 2. Drivers de Decisão (Decision Drivers / Forces)

* **Reset de senha.** A perda pode impedir o acesso até nova solicitação. Uma cópia repete o mesmo link e pode confundir o usuário se o token já tiver sido usado, substituído ou expirado. O Auth controla sua validade a partir da emissão ou atualização por 30 minutos.
* **Estoque baixo.** A perda pode silenciar o alerta até outro cruzamento do limiar. Uma cópia gera ruído e pode provocar triagens repetidas.
* **Recuperação.** Cada falha terminal precisa ficar visível na DLQ correspondente, com tratamento compatível com a sensibilidade do payload.
* **Fronteira de consistência.** Banco e SMTP têm confirmações independentes. O transporte atualmente usado carece de uma garantia de idempotência por chave de negócio.

---

## 3. Opções Consideradas (Considered Options)

1. **Reserva com lease.** Coordenar tentativas em voo com uma reserva temporária antes de enviar e confirmar a marca depois.
2. **Marca definitiva antes do envio.** Persistir a chave e suprimir todas as tentativas posteriores.
3. **Transporte com idempotência.** Passar o `eventId` a um provedor com garantia de deduplicação por chave.
4. **Tentativas pelo menos uma vez e marca depois.** Limitar tentativas por entrega, persistir após retorno SMTP e aceitar duplicatas nas janelas de falha e concorrência.

---

## 4. Decisão Tomada e Justificativa (Decision Outcome)

Adotar a opção 4 nos dois fluxos. Consultar a marca existente antes de SMTP, enviar fora da transação e registrar em transação curta depois do retorno bem-sucedido. A inserção absorve conflito em `event_id` na PK existente. O listener conclui com sucesso após confirmação da transação ou quando encontra uma marca já confirmada. Falhas elegíveis seguem o orçamento de retry por entrega. Rejeições terminais vão à DLQ.

### Consequências e Trade-offs

* A ausência de marca permite nova tentativa. Isso preserva a recuperação de falhas anteriores ao envio e evita perda silenciosa causada por uma marca antecipada.
* A combinação do retry e da reentrega admite múltiplas chamadas SMTP para o mesmo evento. Um timeout após a transmissão pode ser ambíguo. A chave única garante no máximo uma linha, e a confirmação SMTP indica aceitação pelo servidor até aquele ponto do protocolo.
* O reset duplicado mantém o mesmo token e prazo. A recuperação de mensagens antigas exige decisão humana e considera o Auth como fonte de validade. O estoque duplicado mantém o mesmo `eventId` e representa o mesmo fato histórico. Considerar o estado atual antes de reaplicar.
* A porta interna de envio recebe a chave de negócio para preservar a opção de adotar outro transporte. O adaptador SMTP atual não dispõe de deduplicação garantida pelo destinatário ou provedor.

---

## 5. Prós e Contras das Opções Analisadas (Pros & Cons)

### Opção 1 — Reserva com lease

* **Prós.** Reduz chamadas SMTP sobrepostas enquanto a reserva permanece válida.
* **Contras.** Exige recuperação de reservas vencidas e fencing das transições para impedir que o dono antigo confirme estado depois de perder a reserva. Mesmo com fencing no banco, SMTP pode ter aceitado antes da falha e pode voltar a receber o envio. Reavaliar com medições de concorrência e impacto das duplicatas.

### Opção 2 — Marca definitiva antes do envio

* **Prós.** Suprime concorrentes antes de chamar SMTP.
* **Contras.** Uma falha entre a marca e o envio perde o efeito e induz ACK em futuras entregas. Para reset, o usuário fica à espera do link. Para estoque, o alerta pode desaparecer até o próximo cruzamento.

### Opção 3 — Transporte com idempotência

* **Prós.** Um provedor que honre a chave pode reduzir o efeito duplicado dentro da janela coberta.
* **Contras.** Exige contrato explícito de escopo da chave, equivalência de payload, comportamento de reenvio, retenção e duração frente ao replay. O ganho depende de evidência dessas garantias sob falha. SMTP atual não oferece esse contrato.

### Opção 4 — Marca após envio com retry limitado

* **Prós.** Preserva a tentativa de envio em reentregas sem marca, mantém compatibilidade com a chave existente e separa a espera SMTP das transações.
* **Contras.** Aceita duplicatas e exige monitoramento e triagem de DLQ. O orçamento limita tentativas por entrega. Uma nova entrega pode iniciar outro orçamento.

---

## 6. Estratégia de Validação & Testes de Carga/Concorrência (Verification & Testing)

### Cenário de Teste Automatizado

* Exercitar os dois fluxos com RabbitMQ e PostgreSQL reais. Controlar o transportador e a falha de commit nos testes. Na corrida, usar uma barreira depois que ambos os processamentos observaram ausência da chave.

### Critérios de Aceite (Asserts)

1. Uma entrega posterior a um commit concluído é suprimida antes de SMTP.
2. Duas entregas concorrentes forçadas a observar ausência da chave podem fazer duas chamadas SMTP, mas produzem uma só marca. O conflito não converte o processamento em erro de unicidade.
3. Após retorno SMTP e falha antes do commit, uma nova entrega com o mesmo `eventId` pode chamar SMTP novamente e confirmar a única marca.
4. Falha recuperável até o limite termina na DLQ correspondente. Falha terminal de contrato segue diretamente à DLQ. Um evento válido posterior pode progredir na fila.
5. A observabilidade diferencia supressão, falha do envio, conflito após envio e confirmação da marca. A conclusão local não comprova entrega na caixa.

---

## 7. Referências e Links Relevantes

* [DEBT-ARCH-007 — Plano de implementação](../debt/DEBT-ARCH-007/README.md)
* [ADR-0004 — Outbox de inventário](0004-transactional-outbox-with-skip-locked.md)
* [ADR-0008 — Deduplicação no consumidor e evolução de mensagens](0008-distributed-idempotent-consumer-and-schema-evolution.md)
* [EmailConsumer](../../apps/mail-service/src/main/java/mail/service/EmailConsumer.java)
* [ProcessedEvent](../../apps/mail-service/src/main/java/mail/model/ProcessedEvent.java)
