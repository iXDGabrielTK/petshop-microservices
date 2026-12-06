/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.Session;
import mail.config.MailFailureClassification;
import mail.config.MailFailureClassification.FailureCategory;
import mail.config.MailFailureClassification.SmtpFailureDetail;
import mail.config.MailFailureClassifier;
import mail.config.RabbitMQConfig;
import mail.message.EstoqueBaixoMessage;
import mail.message.PasswordResetMessage;
import mail.repository.ProcessedEventRepository;
import mail.service.ControlledSmtpServer.Behavior;
import mail.service.ControlledSmtpServer.CapturedEmail;
import org.eclipse.angus.mail.util.PropUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.MessagePropertiesBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@Testcontainers
@SpringBootTest
@Timeout(value = 45, unit = TimeUnit.SECONDS)
@DisplayName("EmailConsumer — Sessão SMTP real, timeouts, From, texto 30min e tratamento de falhas")
class EmailConsumerSmtpIT {

    private static final String CONFIGURED_FROM = "no-reply@petshop.local";
    private static final String OPS_ADMIN_EMAIL = "ops-admin@petshop.local";
    private static final String FRONTEND_BASE_URL = "https://petshop.example";

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine");

    @Container
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3-management");

    private static ControlledSmtpServer smtpServer;

    @BeforeAll
    static void startSmtpServer() throws IOException {
        smtpServer = new ControlledSmtpServer();
    }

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

        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> String.valueOf(smtpServer.getPort()));
        registry.add("spring.mail.properties.mail.smtp.connectiontimeout", () -> "500");
        registry.add("spring.mail.properties.mail.smtp.timeout", () -> "500");
        registry.add("spring.mail.properties.mail.smtp.writetimeout", () -> "500");
        registry.add("mail.from", () -> CONFIGURED_FROM);
        registry.add("initial.admin.email", () -> OPS_ADMIN_EMAIL);
        registry.add("frontend.base-url", () -> FRONTEND_BASE_URL);
        registry.add("management.health.mail.enabled", () -> "false");
    }

    @Autowired
    private JavaMailSenderImpl mailSender;

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private ProcessedEventRepository processedEventRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MailFailureClassifier failureClassifier;

    private final Logger consumerLogger = (Logger) LoggerFactory.getLogger(EmailConsumer.class);
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        amqpAdmin.purgeQueue(RabbitMQConfig.QUEUE_NAME, false);
        amqpAdmin.purgeQueue(RabbitMQConfig.DLQ_QUEUE_NAME, false);
        amqpAdmin.purgeQueue(RabbitMQConfig.LOW_STOCK_QUEUE, false);
        amqpAdmin.purgeQueue(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME, false);

        processedEventRepository.deleteAll();
        smtpServer.reset(Behavior.ACCEPT);

        logAppender = new ListAppender<>();
        logAppender.start();
        consumerLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDownLogs() {
        if (logAppender != null) {
            consumerLogger.detachAppender(logAppender);
            logAppender.stop();
        }
    }

    @AfterAll
    static void tearDownAll(@Autowired RabbitListenerEndpointRegistry registry) throws IOException {
        if (registry != null) {
            registry.stop();
        }
        if (smtpServer != null) {
            smtpServer.close();
        }
    }

    @Test
    @DisplayName("sessao efetiva do JavaMailSender preserva timeouts finitos, auth e STARTTLS")
    void sessaoEfetivaDoJavaMailSenderPreservaTimeoutsFinitosAuthEStarttls() {
        Session session = mailSender.getSession();
        assertThat(PropUtil.getIntSessionProperty(session, "mail.smtp.connectiontimeout", -1)).isEqualTo(500);
        assertThat(PropUtil.getIntSessionProperty(session, "mail.smtp.timeout", -1)).isEqualTo(500);
        assertThat(PropUtil.getIntSessionProperty(session, "mail.smtp.writetimeout", -1)).isEqualTo(500);
        assertThat(session.getProperties().getProperty("mail.smtp.auth")).isEqualTo("true");
        assertThat(session.getProperties().getProperty("mail.smtp.starttls.enable")).isEqualTo("true");
    }

    @Test
    @DisplayName("dois fluxos usam From configurado, destinatarios corretos, texto 30min e logs sem vazamento")
    void doisFluxosUsamFromConfiguradoDestinatariosCorretosETexto30MinSemVazamento() throws Exception {
        String resetId = "evt-smtp-reset-" + UUID.randomUUID();
        String stockId = "evt-smtp-stock-" + UUID.randomUUID();
        String recipient = "cliente-real@petshop.local";
        String token = "tok-secreto-smtp-" + UUID.randomUUID();
        String expectedLink = FRONTEND_BASE_URL + "/redefinir-senha?token=" + token;

        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, resetId, recipient, token, "Lucas"));

        enviarEstoqueBaixoSemTypeId(
                new EstoqueBaixoMessage(1, stockId, "Ração Premium", new BigDecimal("2.000"), new BigDecimal("5.000")));

        await()
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    assertThat(smtpServer.getCapturedEmails()).hasSize(2);
                    assertThat(processedEventRepository.existsByEventId(resetId)).isTrue();
                    assertThat(processedEventRepository.existsByEventId(stockId)).isTrue();
                    assertThat(processedEventRepository.count()).isEqualTo(2L);
                });

        CapturedEmail resetMail = smtpServer.getCapturedEmails().stream()
                .filter(m -> m.subject().contains("Recuperação de Senha"))
                .findFirst()
                .orElseThrow();
        assertThat(resetMail.envelopeFrom()).isEqualTo(CONFIGURED_FROM);
        assertThat(resetMail.fromHeaders()).containsExactly(CONFIGURED_FROM);
        assertThat(resetMail.envelopeTo()).containsExactly(recipient);
        assertThat(resetMail.toHeaders()).containsExactly(recipient);
        assertThat(resetMail.decodedBody())
                .contains("link válido por 30 minutos a partir da solicitação")
                .contains(expectedLink)
                .doesNotContain("1 hora");

        CapturedEmail stockMail = smtpServer.getCapturedEmails().stream()
                .filter(m -> m.subject().contains("Estoque Baixo"))
                .findFirst()
                .orElseThrow();
        assertThat(stockMail.envelopeFrom()).isEqualTo(CONFIGURED_FROM);
        assertThat(stockMail.fromHeaders()).containsExactly(CONFIGURED_FROM);
        assertThat(stockMail.envelopeTo()).containsExactly(OPS_ADMIN_EMAIL);
        assertThat(stockMail.toHeaders()).containsExactly(OPS_ADMIN_EMAIL);
        assertThat(stockMail.decodedBody()).contains("Ração Premium");

        assertThat(logAppender.list).noneSatisfy(ev -> {
            String msg = ev.getFormattedMessage();
            assertThat(msg).containsAnyOf(recipient, token, expectedLink);
        });
    }

    @Test
    @DisplayName("SMTP sem resposta falha pelo timeout de leitura, esgota retry para DLQ e recupera evento seguinte")
    void smtpSemRespostaFalhaPorTimeoutDeLeituraEsgotaRetryEDepoisRecupera() {
        String stalledId = "evt-stall-greet-" + UUID.randomUUID();
        String healthyId = "evt-after-stall-" + UUID.randomUUID();

        smtpServer.setDefaultBehavior(Behavior.STALL_ON_GREETING);

        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, stalledId, "stall@petshop.local", "tok-stall", "Ana"));

        await()
                .atMost(20, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(150))
                .untilAsserted(() -> {
                    assertThat(smtpServer.getConnectionAttempts()).isEqualTo(3);
                    assertThat(contarMensagensNaFila(RabbitMQConfig.DLQ_QUEUE_NAME)).isEqualTo(1L);
                });

        assertThat(processedEventRepository.existsByEventId(stalledId)).isFalse();
        assertThat(processedEventRepository.count()).isZero();

        Message dlqMsg = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 5000);
        assertThat(dlqMsg).isNotNull();
        assertThat(new String(dlqMsg.getBody(), StandardCharsets.UTF_8)).contains(stalledId);
        assertXDeath(dlqMsg, RabbitMQConfig.QUEUE_NAME, "rejected", 1L);

        smtpServer.setDefaultBehavior(Behavior.ACCEPT);
        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, healthyId, "ok@petshop.local", "tok-ok", "Ana"));

        await()
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    assertThat(processedEventRepository.existsByEventId(healthyId)).isTrue();
                    assertThat(smtpServer.getCapturedEmails()).hasSize(1);
                });
    }

    @Test
    @DisplayName("rejeicao SMTP permanente (550) em sessao controlada faz 1 tentativa, zero marcas e vai a DLQ")
    void rejeicaoSmtpPermanenteEmSessaoControladaVaiDiretoParaDlq() {
        String eventId = "evt-smtp-550-" + UUID.randomUUID();
        smtpServer.setDefaultBehavior(Behavior.REJECT_RCPT_PERMANENT);

        long inicioNs = System.nanoTime();
        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, eventId, "desconhecido@petshop.local", "tok-550", "Ana"));

        Message dlqMsg = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 5000);
        long decorridoMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicioNs);

        assertThat(dlqMsg).isNotNull();
        assertThat(decorridoMs).isLessThan(2500L);
        assertThat(new String(dlqMsg.getBody(), StandardCharsets.UTF_8)).contains(eventId);
        assertXDeath(dlqMsg, RabbitMQConfig.QUEUE_NAME, "rejected", 1L);
        assertThat(smtpServer.getConnectionAttempts()).isEqualTo(1);
        assertThat(smtpServer.getCapturedEmails()).isEmpty();
        assertThat(processedEventRepository.count()).isZero();
    }

    @Test
    @DisplayName("rejeicao SMTP transitoria (451) no estoque baixo esgota retry para DLQ e permite progresso depois")
    void rejeicaoSmtpTransitoria451NoEstoqueBaixoEsgotaRetryEDepoisRecupera() throws Exception {
        String failingId = "evt-smtp-451-" + UUID.randomUUID();
        String healthyId = "evt-smtp-451-ok-" + UUID.randomUUID();

        smtpServer.setDefaultBehavior(Behavior.REJECT_RCPT_TRANSIENT);

        enviarEstoqueBaixoSemTypeId(
                new EstoqueBaixoMessage(1, failingId, "Coleira 451", new BigDecimal("1.000"), new BigDecimal("5.000")));

        await()
                .atMost(20, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(150))
                .untilAsserted(() -> {
                    assertThat(smtpServer.getConnectionAttempts()).isEqualTo(3);
                    assertThat(contarMensagensNaFila(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME)).isEqualTo(1L);
                });

        assertThat(processedEventRepository.count()).isZero();
        Message dlqMsg = rabbitTemplate.receive(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME, 5000);
        assertThat(dlqMsg).isNotNull();
        assertThat(new String(dlqMsg.getBody(), StandardCharsets.UTF_8)).contains(failingId);
        assertXDeath(dlqMsg, RabbitMQConfig.LOW_STOCK_QUEUE, "rejected", 1L);

        smtpServer.setDefaultBehavior(Behavior.ACCEPT);
        enviarEstoqueBaixoSemTypeId(
                new EstoqueBaixoMessage(1, healthyId, "Coleira Recuperada", new BigDecimal("2.000"), new BigDecimal("5.000")));

        await()
                .atMost(10, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    assertThat(processedEventRepository.existsByEventId(healthyId)).isTrue();
                    assertThat(smtpServer.getCapturedEmails()).hasSize(1);
                });
        assertThat(smtpServer.getCapturedEmails().get(0).fromHeaders()).containsExactly(CONFIGURED_FROM);
    }

    @Test
    @DisplayName("timeout ambiguo apos transmissao DATA nao grava marca e reentrega preserva token sem vazar logs")
    void timeoutAmbiguoAposTransmissaoDataPermiteNovaTentativaComMesmoToken() {
        String eventId = "evt-post-data-" + UUID.randomUUID();
        String recipient = "ambiguo@petshop.local";
        String token = "tok-ambiguo-" + UUID.randomUUID();
        String expectedLink = FRONTEND_BASE_URL + "/redefinir-senha?token=" + token;

        smtpServer.enqueueBehaviors(Behavior.STALL_AFTER_DATA_BODY, Behavior.ACCEPT);

        rabbitTemplate.convertAndSend(
                RabbitMQConfig.EXCHANGER_NAME,
                RabbitMQConfig.ROUTING_KEY,
                new PasswordResetMessage(1, eventId, recipient, token, "Bruno"));

        await()
                .atMost(15, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    assertThat(smtpServer.getConnectionAttempts()).isEqualTo(2);
                    assertThat(smtpServer.getCapturedEmails()).hasSize(2);
                    assertThat(processedEventRepository.existsByEventId(eventId)).isTrue();
                    assertThat(processedEventRepository.count()).isEqualTo(1L);
                });

        CapturedEmail primeira = smtpServer.getCapturedEmails().get(0);
        CapturedEmail segunda = smtpServer.getCapturedEmails().get(1);
        assertThat(primeira.decodedBody()).contains(expectedLink);
        assertThat(segunda.decodedBody()).isEqualTo(primeira.decodedBody());
        assertThat(rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE_NAME, 200)).isNull();

        assertThat(logAppender.list).anySatisfy(ev -> assertThat(ev.getFormattedMessage())
                .contains("AMBIGUOUS_COMMUNICATION_FAILURE")
                .contains("estadoEnvio=INDETERMINADO")
                .contains(eventId));
        assertThat(logAppender.list).allSatisfy(ev -> {
            assertThat(ev.getThrowableProxy()).isNull();
            assertThat(ev.getFormattedMessage()).doesNotContain(recipient, token, expectedLink);
        });
    }

    @Test
    @DisplayName("erro de conexao antes da transmissao distingue-se da falha ambigua pos-transmissao")
    void erroDeConexaoAntesDaTransmissaoDistingueSeDaFalhaAmbigua() throws Exception {
        int portaFechada;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            portaFechada = socket.getLocalPort();
        }

        JavaMailSenderImpl closedPortSender = new JavaMailSenderImpl();
        closedPortSender.setHost("127.0.0.1");
        closedPortSender.setPort(portaFechada);
        closedPortSender.setUsername("test");
        closedPortSender.setPassword("test");
        Properties props = new Properties();
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.starttls.enable", "true");
        props.put("mail.smtp.connectiontimeout", "500");
        props.put("mail.smtp.timeout", "500");
        props.put("mail.smtp.writetimeout", "500");
        closedPortSender.setJavaMailProperties(props);

        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(CONFIGURED_FROM);
        message.setTo("connect@petshop.local");
        message.setSubject("Teste conexão");
        message.setText("Corpo");

        final Throwable[] captured = new Throwable[1];
        assertThatThrownBy(() -> closedPortSender.send(message))
                .isInstanceOf(MailException.class)
                .satisfies(ex -> captured[0] = ex);

        MailFailureClassification classification = failureClassifier.classify(captured[0]);
        assertThat(classification.category()).isEqualTo(FailureCategory.SMTP_TRANSIENT);
        assertThat(classification.retryable()).isTrue();
        assertThat(classification.smtpDetail()).isEqualTo(SmtpFailureDetail.CONNECTION_ERROR_BEFORE_TRANSMISSION);
    }

    private void enviarEstoqueBaixoSemTypeId(EstoqueBaixoMessage payload) throws Exception {
        String json = objectMapper.writeValueAsString(payload);
        MessageProperties props = MessagePropertiesBuilder.newInstance()
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setContentEncoding(StandardCharsets.UTF_8.name())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId("outbox-" + payload.eventId())
                .setCorrelationId("corr-" + payload.eventId())
                .setHeader("x-outbox-id", 1L)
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
