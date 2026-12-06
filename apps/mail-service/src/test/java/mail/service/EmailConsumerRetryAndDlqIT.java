/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import mail.config.MailListenerRetryPolicy;
import mail.config.RabbitMQConfig;
import mail.message.EstoqueBaixoMessage;
import mail.message.PasswordResetMessage;
import mail.repository.ProcessedEventRepository;
import org.aopalliance.aop.Advice;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.MessagePropertiesBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.retry.backoff.ExponentialBackOffPolicy;
import org.springframework.retry.interceptor.RetryOperationsInterceptor;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@Testcontainers
@SpringBootTest
@DisplayName("EmailConsumer — Retry limitado, DLQ e progresso nas duas filas")
class EmailConsumerRetryAndDlqIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine");

    @Container
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3-management");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");

        registry.add("spring.rabbitmq.host", rabbitmq::getHost);
        registry.add("spring.rabbitmq.port", rabbitmq::getAmqpPort);
        registry.add("spring.rabbitmq.username", rabbitmq::getAdminUsername);
        registry.add("spring.rabbitmq.password", rabbitmq::getAdminPassword);
        registry.add("management.health.mail.enabled", () -> "false");
        registry.add("mail.from", () -> "no-reply@petshop.local");
    }

    @MockitoBean
    private JavaMailSender mailSender;

    @MockitoSpyBean
    private ProcessedEventRepository processedEventRepository;

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory;

    @BeforeEach
    void setUp() {
        amqpAdmin.purgeQueue(RabbitMQConfig.QUEUE_NAME, false);
        amqpAdmin.purgeQueue(RabbitMQConfig.DLQ_QUEUE_NAME, false);
        amqpAdmin.purgeQueue(RabbitMQConfig.LOW_STOCK_QUEUE, false);
        amqpAdmin.purgeQueue(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME, false);

        processedEventRepository.deleteAll();
        Mockito.reset(mailSender);
        Mockito.clearInvocations(mailSender, processedEventRepository);
    }

    @AfterAll
    static void tearDownAll(@Autowired RabbitListenerEndpointRegistry registry) {
        if (registry != null) {
            registry.stop();
        }
    }

    @Test
    @DisplayName("contexto deve configurar uma única cadeia de retry stateless com 3 tentativas, backoff 1s/2x e defaultRequeueRejected=false")
    void contextoDeveConfigurarCadeiaUnicaDeRetryStatelessEDefaultRequeueFalse() {
        Advice[] adviceChain = (Advice[]) ReflectionTestUtils.getField(rabbitListenerContainerFactory, "adviceChain");
        assertThat(adviceChain).hasSize(1);
        assertThat(adviceChain[0]).isInstanceOf(RetryOperationsInterceptor.class);

        Boolean defaultRequeueRejected = (Boolean) ReflectionTestUtils.getField(
                rabbitListenerContainerFactory, "defaultRequeueRejected");
        assertThat(defaultRequeueRejected).isFalse();

        RetryOperationsInterceptor interceptor = (RetryOperationsInterceptor) adviceChain[0];
        RetryTemplate retryTemplate = (RetryTemplate) ReflectionTestUtils.getField(interceptor, "retryOperations");
        assertThat(retryTemplate).isNotNull();

        Object retryPolicy = ReflectionTestUtils.getField(retryTemplate, "retryPolicy");
        assertThat(retryPolicy).isInstanceOf(MailListenerRetryPolicy.class);
        assertThat(((MailListenerRetryPolicy) retryPolicy).getMaxAttempts()).isEqualTo(3);

        Object backOffPolicy = ReflectionTestUtils.getField(retryTemplate, "backOffPolicy");
        assertThat(backOffPolicy).isInstanceOf(ExponentialBackOffPolicy.class);
        ExponentialBackOffPolicy exp = (ExponentialBackOffPolicy) backOffPolicy;
        assertThat(exp.getInitialInterval()).isEqualTo(1000L);
        assertThat(exp.getMultiplier()).isEqualTo(2.0);
        assertThat(exp.getMaxInterval()).isEqualTo(10000L);
    }

    @Test
    @DisplayName("retry deve recuperar na terceira tentativa com backoff 1s e 2s no reset de senha")
    void retryDeveRecuperarNaTerceiraTentativaComBackoffNoResetDeSenha() {
        String eventId = "evt-retry-reset-" + UUID.randomUUID();
        List<Long> instantesNs = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger chamadas = new AtomicInteger();

        doAnswer(inv -> {
            instantesNs.add(System.nanoTime());
            if (chamadas.incrementAndGet() < 3) {
                throw new MailSendException("SMTP temporariamente indisponivel");
            }
            return null;
        }).when(mailSender).send(any(SimpleMailMessage.class));

        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, eventId, "cliente@petshop.local", "tok-" + eventId, "Gabriel"));

        await()
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    verify(mailSender, times(3)).send(any(SimpleMailMessage.class));
                    assertThat(processedEventRepository.existsByEventId(eventId)).isTrue();
                    assertThat(processedEventRepository.count()).isEqualTo(1L);
                });

        assertThat(instantesNs).hasSize(3);
        long intervalo1Ms = TimeUnit.NANOSECONDS.toMillis(instantesNs.get(1) - instantesNs.get(0));
        long intervalo2Ms = TimeUnit.NANOSECONDS.toMillis(instantesNs.get(2) - instantesNs.get(1));
        long totalMs = TimeUnit.NANOSECONDS.toMillis(instantesNs.get(2) - instantesNs.get(0));
        assertThat(intervalo1Ms).isGreaterThanOrEqualTo(700L);
        assertThat(intervalo2Ms).isGreaterThanOrEqualTo(1500L);
        assertThat(totalMs).isGreaterThanOrEqualTo(2500L);

        await()
                .during(Duration.ofMillis(1200))
                .atMost(Duration.ofSeconds(3))
                .untilAsserted(() -> {
                    verify(mailSender, times(3)).send(any(SimpleMailMessage.class));
                    assertThat(processedEventRepository.count()).isEqualTo(1L);
                });

        assertThat(rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 200)).isNull();
    }

    @Test
    @DisplayName("retry deve recuperar na terceira tentativa no alerta de estoque baixo sem __TypeId__")
    void retryDeveRecuperarNaTerceiraTentativaNoEstoqueBaixoSemTypeId() throws Exception {
        String eventId = "evt-retry-stock-" + UUID.randomUUID();
        List<Long> instantesNs = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger chamadas = new AtomicInteger();

        doAnswer(inv -> {
            instantesNs.add(System.nanoTime());
            if (chamadas.incrementAndGet() < 3) {
                throw new MailSendException("SMTP temporariamente indisponivel");
            }
            return null;
        }).when(mailSender).send(any(SimpleMailMessage.class));

        enviarEstoqueBaixoSemTypeId(
                new EstoqueBaixoMessage(1, eventId, "Ração Retry", new BigDecimal("2.000"), new BigDecimal("5.000")),
                "outbox-retry-1",
                "corr-retry-1",
                10L);

        await()
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    verify(mailSender, times(3)).send(any(SimpleMailMessage.class));
                    assertThat(processedEventRepository.existsByEventId(eventId)).isTrue();
                    assertThat(processedEventRepository.count()).isEqualTo(1L);
                });

        assertThat(instantesNs).hasSize(3);
        long intervalo1Ms = TimeUnit.NANOSECONDS.toMillis(instantesNs.get(1) - instantesNs.get(0));
        long intervalo2Ms = TimeUnit.NANOSECONDS.toMillis(instantesNs.get(2) - instantesNs.get(1));
        assertThat(intervalo1Ms).isGreaterThanOrEqualTo(700L);
        assertThat(intervalo2Ms).isGreaterThanOrEqualTo(1500L);

        await()
                .during(Duration.ofMillis(1200))
                .atMost(Duration.ofSeconds(3))
                .untilAsserted(() -> verify(mailSender, times(3)).send(any(SimpleMailMessage.class)));

        assertThat(rabbitTemplate.receive(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME, 200)).isNull();
    }

    @Test
    @DisplayName("esgotamento de retry no reset deve enviar para DLQ e permitir progresso do evento seguinte")
    void esgotamentoDeRetryDeveEnviarParaDlqEPermitirProgressoDoEventoSeguinteNoReset() {
        String failingId = "evt-fail-reset-" + UUID.randomUUID();
        String healthyId = "evt-ok-reset-" + UUID.randomUUID();

        doAnswer(inv -> {
            SimpleMailMessage msg = inv.getArgument(0);
            if (msg.getText() != null && msg.getText().contains(failingId)) {
                throw new MailSendException("SMTP indisponivel para " + failingId);
            }
            return null;
        }).when(mailSender).send(any(SimpleMailMessage.class));

        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, failingId, "falha@petshop.local", failingId, "Cliente Falha"));

        await()
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(150))
                .untilAsserted(() -> {
                    verify(mailSender, times(3)).send(any(SimpleMailMessage.class));
                    assertThat(contarMensagensNaFila(RabbitMQConfig.DLQ_QUEUE_NAME)).isEqualTo(1L);
                });

        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, healthyId, "ok@petshop.local", healthyId, "Cliente Saudavel"));

        await()
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    assertThat(processedEventRepository.existsByEventId(healthyId)).isTrue();
                    assertThat(contarMensagensNaFila(RabbitMQConfig.QUEUE_NAME)).isZero();
                });

        await()
                .during(Duration.ofMillis(1000))
                .atMost(Duration.ofSeconds(3))
                .untilAsserted(() -> verify(mailSender, times(4)).send(any(SimpleMailMessage.class)));

        assertThat(processedEventRepository.existsByEventId(failingId)).isFalse();
        assertThat(processedEventRepository.count()).isEqualTo(1L);

        Message dlqMsg = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 5000);
        assertThat(dlqMsg).isNotNull();
        assertThat(new String(dlqMsg.getBody(), StandardCharsets.UTF_8)).contains(failingId);
        assertXDeath(dlqMsg, RabbitMQConfig.QUEUE_NAME, "rejected", 1L);
    }

    @Test
    @DisplayName("esgotamento de retry no estoque baixo deve enviar para DLQ e permitir progresso do evento seguinte")
    void esgotamentoDeRetryDeveEnviarParaDlqEPermitirProgressoDoEventoSeguinteNoEstoqueBaixo() throws Exception {
        String failingId = "evt-fail-stock-" + UUID.randomUUID();
        String failingProduct = "ProdutoFalha-" + UUID.randomUUID();
        String healthyId = "evt-ok-stock-" + UUID.randomUUID();

        doAnswer(inv -> {
            SimpleMailMessage msg = inv.getArgument(0);
            if (msg.getSubject() != null && msg.getSubject().contains(failingProduct)) {
                throw new MailSendException("SMTP indisponivel para " + failingProduct);
            }
            return null;
        }).when(mailSender).send(any(SimpleMailMessage.class));

        enviarEstoqueBaixoSemTypeId(
                new EstoqueBaixoMessage(1, failingId, failingProduct, new BigDecimal("1.000"), new BigDecimal("5.000")),
                "outbox-fail-1",
                "corr-fail-1",
                20L);

        await()
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(150))
                .untilAsserted(() -> {
                    verify(mailSender, times(3)).send(any(SimpleMailMessage.class));
                    assertThat(contarMensagensNaFila(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME)).isEqualTo(1L);
                });

        enviarEstoqueBaixoSemTypeId(
                new EstoqueBaixoMessage(1, healthyId, "Produto Saudavel", new BigDecimal("2.000"), new BigDecimal("5.000")),
                "outbox-ok-2",
                "corr-ok-2",
                21L);

        await()
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    assertThat(processedEventRepository.existsByEventId(healthyId)).isTrue();
                    assertThat(contarMensagensNaFila(RabbitMQConfig.LOW_STOCK_QUEUE)).isZero();
                });

        await()
                .during(Duration.ofMillis(1000))
                .atMost(Duration.ofSeconds(3))
                .untilAsserted(() -> verify(mailSender, times(4)).send(any(SimpleMailMessage.class)));

        assertThat(processedEventRepository.existsByEventId(failingId)).isFalse();
        assertThat(processedEventRepository.count()).isEqualTo(1L);

        Message dlqMsg = rabbitTemplate.receive(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME, 5000);
        assertThat(dlqMsg).isNotNull();
        assertThat(new String(dlqMsg.getBody(), StandardCharsets.UTF_8)).contains(failingId);
        assertXDeath(dlqMsg, RabbitMQConfig.LOW_STOCK_QUEUE, "rejected", 1L);
    }

    @Test
    @DisplayName("rejeicao SMTP permanente (550) deve ir direto para DLQ sem retry")
    void rejeicaoSmtpPermanenteDeveIrDiretoParaDlqSemRetry() {
        String eventId = "evt-perm-550-" + UUID.randomUUID();
        doThrow(new MailSendException(Map.of(
                new Object(),
                new SMTPSendFailedException("RCPT TO", 550, "550 User unknown", null, null, null, null))))
                .when(mailSender).send(any(SimpleMailMessage.class));

        long inicioNs = System.nanoTime();
        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, eventId, "desconhecido@petshop.local", "tok", "Usuario"));

        Message dlqMsg = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 5000);
        long decorridoMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicioNs);

        assertThat(dlqMsg).isNotNull();
        assertThat(decorridoMs).isLessThan(2500L);
        assertThat(new String(dlqMsg.getBody(), StandardCharsets.UTF_8)).contains(eventId);
        assertXDeath(dlqMsg, RabbitMQConfig.QUEUE_NAME, "rejected", 1L);

        verify(mailSender, times(1)).send(any(SimpleMailMessage.class));
        assertThat(processedEventRepository.count()).isZero();
    }

    @Test
    @DisplayName("validacao terminal nos dois fluxos deve enviar para DLQ sem chamar SMTP e sem retry")
    void validacaoTerminalDeveEnviarParaDlqSemSmtpNosDoisFluxos() throws Exception {
        String resetId = "evt-invalid-reset-" + UUID.randomUUID();
        String stockId = "evt-invalid-stock-" + UUID.randomUUID();

        long inicioNs = System.nanoTime();
        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, resetId, "email-invalido", "tok", "Ana"));
        enviarEstoqueBaixoSemTypeId(
                new EstoqueBaixoMessage(1, stockId, "   ", BigDecimal.ONE, BigDecimal.TEN),
                "outbox-inv-1",
                "corr-inv-1",
                30L);

        Message resetDlq = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 5000);
        Message stockDlq = rabbitTemplate.receive(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME, 5000);
        long decorridoMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicioNs);

        assertThat(resetDlq).isNotNull();
        assertThat(stockDlq).isNotNull();
        assertThat(decorridoMs).isLessThan(2500L);
        assertThat(new String(resetDlq.getBody(), StandardCharsets.UTF_8)).contains(resetId);
        assertThat(new String(stockDlq.getBody(), StandardCharsets.UTF_8)).contains(stockId);
        assertXDeath(resetDlq, RabbitMQConfig.QUEUE_NAME, "rejected", 1L);
        assertXDeath(stockDlq, RabbitMQConfig.LOW_STOCK_QUEUE, "rejected", 1L);

        verifyNoInteractions(mailSender);
        assertThat(processedEventRepository.count()).isZero();
    }

    @Test
    @DisplayName("conversao terminal de JSON malformado deve ir para DLQ nos dois fluxos sem entrar no listener")
    void conversaoTerminalDeJsonMalformadoDeveIrParaDlqSemEntrarNoListenerNosDoisFluxos() {
        MessageProperties jsonProps = MessagePropertiesBuilder.newInstance()
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setContentEncoding(StandardCharsets.UTF_8.name())
                .build();
        byte[] payloadMalformado = "{json-malformado".getBytes(StandardCharsets.UTF_8);

        long inicioNs = System.nanoTime();
        rabbitTemplate.send(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new Message(payloadMalformado, jsonProps));
        rabbitTemplate.send(
                RabbitMQConfig.INVENTORY_EXCHANGE,
                RabbitMQConfig.LOW_STOCK_ROUTING_KEY,
                new Message(payloadMalformado, jsonProps));

        Message resetDlq = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 5000);
        Message stockDlq = rabbitTemplate.receive(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME, 5000);
        long decorridoMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicioNs);

        assertThat(resetDlq).isNotNull();
        assertThat(stockDlq).isNotNull();
        assertThat(decorridoMs).isLessThan(2500L);
        assertXDeath(resetDlq, RabbitMQConfig.QUEUE_NAME, "rejected", 1L);
        assertXDeath(stockDlq, RabbitMQConfig.LOW_STOCK_QUEUE, "rejected", 1L);

        verifyNoInteractions(mailSender);
        verify(processedEventRepository, never()).existsByEventId(any());
        verify(processedEventRepository, never()).save(any());
        assertThat(processedEventRepository.count()).isZero();
    }

    @Test
    @DisplayName("repeticao de estoque baixo sem __TypeId__ com headers distintos deve preservar identidade pelo eventId")
    void estoqueBaixoSemTypeIdDevePreservarIdentidadeComHeadersDeTransporteDiferentes() throws Exception {
        String eventId = "evt-ident-" + UUID.randomUUID();
        EstoqueBaixoMessage payload = new EstoqueBaixoMessage(
                1, eventId, "Ração Identidade", new BigDecimal("1.500"), new BigDecimal("5.000"));

        enviarEstoqueBaixoSemTypeId(payload, "outbox-100", "corr-100", 100L);

        await()
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    verify(mailSender, times(1)).send(any(SimpleMailMessage.class));
                    assertThat(processedEventRepository.existsByEventId(eventId)).isTrue();
                });

        enviarEstoqueBaixoSemTypeId(payload, "outbox-200", "corr-200", 200L);

        await()
                .atMost(5, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertThat(contarMensagensNaFila(RabbitMQConfig.LOW_STOCK_QUEUE)).isZero());

        await()
                .during(Duration.ofMillis(1000))
                .atMost(Duration.ofSeconds(3))
                .untilAsserted(() -> {
                    verify(mailSender, times(1)).send(any(SimpleMailMessage.class));
                    assertThat(processedEventRepository.count()).isEqualTo(1L);
                });

        assertThat(rabbitTemplate.receive(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME, 200)).isNull();
    }

    @Test
    @DisplayName("falha transitoria na leitura do banco deve recuperar no orcamento sem chamar SMTP na tentativa falha")
    void falhaTransitoriaNaConsultaAoBancoDeveRecuperarDentroDoOrcamentoSemChamarSmtpNaTentativaFalha() {
        String eventId = "evt-db-transient-" + UUID.randomUUID();
        AtomicInteger leituras = new AtomicInteger();

        doAnswer(inv -> {
            if (leituras.incrementAndGet() == 1) {
                throw new DataAccessResourceFailureException("PostgreSQL temporariamente indisponivel");
            }
            return processedEventRepository.findById(eventId).isPresent();
        }).when(processedEventRepository).existsByEventId(eventId);

        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, eventId, "db@petshop.local", "tok", "Usuario DB"));

        await()
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    assertThat(processedEventRepository.findById(eventId)).isPresent();
                    verify(mailSender, times(1)).send(any(SimpleMailMessage.class));
                });

        verify(processedEventRepository, times(2)).existsByEventId(eventId);
        assertThat(processedEventRepository.count()).isEqualTo(1L);
        assertThat(rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 200)).isNull();
    }

    @Test
    @DisplayName("republicacao com x-death deve esgotar novo orcamento em erro transitorio e descartar fatal de conversao")
    void republicacaoComHistoricoXDeathDeveDistinguirEsgotamentoDeFalhaFatalDeConversao() {
        String eventId = "evt-repub-xdeath-" + UUID.randomUUID();
        doThrow(new MailSendException("SMTP indisponivel"))
                .when(mailSender).send(any(SimpleMailMessage.class));

        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, eventId, "repub@petshop.local", "tok", "Usuario Repub"));

        Message dlq1 = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 15000);
        assertThat(dlq1).isNotNull();
        assertXDeath(dlq1, RabbitMQConfig.QUEUE_NAME, "rejected", 1L);
        verify(mailSender, times(3)).send(any(SimpleMailMessage.class));

        // Republicação mantendo header x-death deve iniciar outro orçamento de 3 tentativas e voltar à DLQ com count=2
        rabbitTemplate.send(RabbitMQConfig.EXCHANGER_NAME, RabbitMQConfig.ROUTING_KEY, dlq1);

        Message dlq2 = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 15000);
        assertThat(dlq2).isNotNull();
        assertXDeath(dlq2, RabbitMQConfig.QUEUE_NAME, "rejected", 2L);
        verify(mailSender, times(6)).send(any(SimpleMailMessage.class));

        // Falha fatal de conversão republicada mantendo x-death é descartada pelo ConditionalRejectingErrorHandler
        MessageProperties jsonProps = MessagePropertiesBuilder.newInstance()
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setContentEncoding(StandardCharsets.UTF_8.name())
                .build();
        rabbitTemplate.send(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new Message("{malformado".getBytes(StandardCharsets.UTF_8), jsonProps));

        Message malformedDlq = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 5000);
        assertThat(malformedDlq).isNotNull();
        assertXDeath(malformedDlq, RabbitMQConfig.QUEUE_NAME, "rejected", 1L);

        rabbitTemplate.send(RabbitMQConfig.EXCHANGER_NAME, RabbitMQConfig.ROUTING_KEY, malformedDlq);

        await()
                .during(Duration.ofMillis(1000))
                .atMost(Duration.ofSeconds(3))
                .untilAsserted(() -> {
                    assertThat(contarMensagensNaFila(RabbitMQConfig.QUEUE_NAME)).isZero();
                    assertThat(contarMensagensNaFila(RabbitMQConfig.DLQ_QUEUE_NAME)).isZero();
                });

        verify(mailSender, times(6)).send(any(SimpleMailMessage.class));
        assertThat(processedEventRepository.count()).isZero();
    }

    private void enviarEstoqueBaixoSemTypeId(
            EstoqueBaixoMessage payload,
            String messageId,
            String correlationId,
            long outboxId) throws Exception {
        String json = objectMapper.writeValueAsString(payload);
        MessageProperties props = MessagePropertiesBuilder.newInstance()
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setContentEncoding(StandardCharsets.UTF_8.name())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId(messageId)
                .setCorrelationId(correlationId)
                .setHeader("x-outbox-id", outboxId)
                .setHeader("x-event-version", 1)
                .build();
        assertThat(props.getHeaders()).doesNotContainKey("__TypeId__");
        rabbitTemplate.send(
                RabbitMQConfig.INVENTORY_EXCHANGE,
                RabbitMQConfig.LOW_STOCK_ROUTING_KEY,
                new Message(json.getBytes(StandardCharsets.UTF_8), props));
    }

    private long contarMensagensNaFila(String queueName) {
        Long count = rabbitTemplate.execute(channel -> channel.messageCount(queueName));
        return count != null ? count : 0L;
    }

    private static void assertXDeath(Message message, String expectedQueue, String expectedReason, long expectedCount) {
        List<Map<String, ?>> xDeath = message.getMessageProperties().getXDeathHeader();
        assertThat(xDeath).isNotNull().isNotEmpty();
        assertThat(xDeath).anySatisfy(entry -> {
            assertThat(entry.get("queue")).isEqualTo(expectedQueue);
            assertThat(entry.get("reason")).isEqualTo(expectedReason);
            assertThat(((Number) entry.get("count")).longValue()).isEqualTo(expectedCount);
        });
    }
}
