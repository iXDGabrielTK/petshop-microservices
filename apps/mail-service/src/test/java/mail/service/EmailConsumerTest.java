/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import mail.message.EstoqueBaixoMessage;
import mail.message.PasswordResetMessage;
import mail.repository.ProcessedEventRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class EmailConsumerTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(EmailConsumer.class);
    private final ListAppender<ILoggingEvent> eventos = new ListAppender<>();

    @BeforeEach
    void capturarEventos() {
        eventos.start();
        logger.addAppender(eventos);
    }

    @AfterEach
    void liberarEventos() {
        logger.detachAppender(eventos);
        eventos.stop();
    }

    @Test
    void mascaraDestinatarioNoLogMesmoComNomeAusente() {
        JavaMailSender sender = mock(JavaMailSender.class);
        EmailConsumer consumer = new EmailConsumer(sender, mock(ProcessedEventRepository.class));
        consumer.receivePasswordResetMessage(new PasswordResetMessage(1, "evt-1", "a@example.test", "token", null));

        assertThat(eventos.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly(
                        "Recebido pedido v1 de reset para: ***@example.test",
                        "✅ Evento evt-1 processado e salvo.");
        var email = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(sender).send(email.capture());
        assertThat(email.getValue().getText()).startsWith("Olá ,\n");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t"})
    void rejeitaSemRequeueQuandoEventIdAusenteEmResetEEstoqueBaixo(String eventIdInvalido) {
        JavaMailSender sender = mock(JavaMailSender.class);
        ProcessedEventRepository repo = mock(ProcessedEventRepository.class);
        EmailConsumer consumer = new EmailConsumer(sender, repo);

        assertThatThrownBy(() -> consumer.receivePasswordResetMessage(
                new PasswordResetMessage(1, eventIdInvalido, "cliente@example.test", "token", "Ana")))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        assertThatThrownBy(() -> consumer.receiveLowStockMessage(
                new EstoqueBaixoMessage(1, eventIdInvalido, "Ração", BigDecimal.ONE, BigDecimal.TEN)))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);

        verifyNoInteractions(sender, repo);
    }

    @ParameterizedTest
    @CsvSource(value = {"NULL", "sem-dominio", "a@@example.test", "ana@", "'a\rb@example.test'"}, nullValues = "NULL")
    void rejeitaSemRequeueQuandoEmailInvalidoEmReset(String emailInvalido) {
        JavaMailSender sender = mock(JavaMailSender.class);
        ProcessedEventRepository repo = mock(ProcessedEventRepository.class);
        EmailConsumer consumer = new EmailConsumer(sender, repo);

        assertThatThrownBy(() -> consumer.receivePasswordResetMessage(
                new PasswordResetMessage(1, "evt-2", emailInvalido, "token", "Ana")))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);

        verifyNoInteractions(sender, repo);
    }

    @Test
    void rejeitaSemRequeueQuandoCamposObrigatoriosForemInvalidosOuNulos() {
        JavaMailSender sender = mock(JavaMailSender.class);
        ProcessedEventRepository repo = mock(ProcessedEventRepository.class);
        EmailConsumer consumer = new EmailConsumer(sender, repo);

        assertThatThrownBy(() -> consumer.receivePasswordResetMessage(null))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        assertThatThrownBy(() -> consumer.receivePasswordResetMessage(
                new PasswordResetMessage(1, "evt-3", "a@example.test", "  ", "Ana")))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        assertThatThrownBy(() -> consumer.receiveLowStockMessage(null))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        assertThatThrownBy(() -> consumer.receiveLowStockMessage(
                new EstoqueBaixoMessage(1, "evt-4", "  ", BigDecimal.ONE, BigDecimal.TEN)))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        assertThatThrownBy(() -> consumer.receiveLowStockMessage(
                new EstoqueBaixoMessage(1, "evt-5", "Ração", null, BigDecimal.TEN)))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);

        verifyNoInteractions(sender, repo);
    }

    @Test
    void sanitizaSomenteOsCamposInterpoladosEMascaraDestinatarioNoLog() {
        JavaMailSender sender = mock(JavaMailSender.class);
        EmailConsumer consumer = new EmailConsumer(sender, mock(ProcessedEventRepository.class));
        ReflectionTestUtils.setField(consumer, "adminEmail", "admin@example.test");
        ReflectionTestUtils.setField(consumer, "frontendBaseUrl", "https://loja.example");
        consumer.receiveLowStockMessage(new EstoqueBaixoMessage(1, "evt-low-1", "Ração\r\n\tseca", BigDecimal.ONE, BigDecimal.TEN));
        consumer.receivePasswordResetMessage(new PasswordResetMessage(1, "evento\r\nreset", "alice@example.test", "token", "Ana\r\nSilva"));

        var emails = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(sender, times(2)).send(emails.capture());
        var estoque = emails.getAllValues().get(0);
        assertThat(estoque.getSubject()).isEqualTo("[v1] ALERTA: Estoque Baixo - Ração seca");
        assertThat(estoque.getText()).startsWith("Produto: Ração seca\nEstoque Atual:");
        var reset = emails.getAllValues().get(1);
        assertThat(reset.getTo()).containsExactly("alice@example.test");
        assertThat(reset.getText()).startsWith("Olá Ana Silva,\n").contains("https://loja.example/redefinir-senha?token=token");
        assertThat(eventos.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "Recebido alerta v1 de estoque: Ração seca",
                "✅ Evento evt-low-1 processado e salvo.",
                "Recebido pedido v1 de reset para: a***@example.test",
                "✅ Evento evento reset processado e salvo.");
    }

    @Test
    void configuraFromNosDoisFluxosEInforma30MinutosPreservandoTokenNaRepeticao() {
        JavaMailSender sender = mock(JavaMailSender.class);
        ProcessedEventRepository repo = mock(ProcessedEventRepository.class);
        EmailConsumer consumer = new EmailConsumer(sender, repo);
        ReflectionTestUtils.setField(consumer, "mailFrom", "no-reply@petshop.local");
        ReflectionTestUtils.setField(consumer, "adminEmail", "admin@example.test");
        ReflectionTestUtils.setField(consumer, "frontendBaseUrl", "https://loja.example");

        PasswordResetMessage resetMsg = new PasswordResetMessage(
                1, "evt-reset-30m", "cliente@example.test", "tok-secreto-abc", "Carlos");
        consumer.receivePasswordResetMessage(resetMsg);
        consumer.receivePasswordResetMessage(resetMsg);
        consumer.receiveLowStockMessage(new EstoqueBaixoMessage(
                1, "evt-stock-from", "Areia Higiênica", BigDecimal.ONE, BigDecimal.TEN));

        var emails = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(sender, times(3)).send(emails.capture());

        SimpleMailMessage reset1 = emails.getAllValues().get(0);
        SimpleMailMessage reset2 = emails.getAllValues().get(1);
        SimpleMailMessage estoque = emails.getAllValues().get(2);

        assertThat(reset1.getFrom()).isEqualTo("no-reply@petshop.local");
        assertThat(reset1.getTo()).containsExactly("cliente@example.test");
        assertThat(reset1.getText())
                .contains("link válido por 30 minutos a partir da solicitação")
                .contains("https://loja.example/redefinir-senha?token=tok-secreto-abc")
                .doesNotContain("1 hora");
        assertThat(reset2.getText()).isEqualTo(reset1.getText());

        assertThat(estoque.getFrom()).isEqualTo("no-reply@petshop.local");
        assertThat(estoque.getTo()).containsExactly("admin@example.test");
    }

    @Test
    void logDeFalhaNaoVazaSegredosDestinatarioOuLinkERegistraCategoriaAmbigua() {
        JavaMailSender sender = mock(JavaMailSender.class);
        ProcessedEventRepository repo = mock(ProcessedEventRepository.class);
        EmailConsumer consumer = new EmailConsumer(sender, repo);
        ReflectionTestUtils.setField(consumer, "mailFrom", "no-reply@petshop.local");
        ReflectionTestUtils.setField(consumer, "frontendBaseUrl", "https://loja.example");

        String destinatario = "segredo-destinatario@example.test";
        String token = "tok-super-secreto-999";
        String link = "https://loja.example/redefinir-senha?token=" + token;
        String credencial = "senha-smtp-secreta";

        doThrow(new MailSendException(
                "Falha ao enviar para " + destinatario + " link=" + link + " auth=" + credencial,
                new SocketTimeoutException("Read timed out")))
                .when(sender).send(any(SimpleMailMessage.class));

        PasswordResetMessage resetMsg = new PasswordResetMessage(1, "evt-ambig-1", destinatario, token, "Maria");

        assertThatThrownBy(() -> consumer.receivePasswordResetMessage(resetMsg))
                .isInstanceOf(MailSendException.class);

        verify(repo, never()).save(any());
        assertThat(eventos.list)
                .anySatisfy(ev -> {
                    assertThat(ev.getThrowableProxy()).isNull();
                    assertThat(ev.getFormattedMessage())
                            .contains("PASSWORD_RESET")
                            .contains("evt-ambig-1")
                            .contains("SMTP_TRANSIENT")
                            .contains("AMBIGUOUS_COMMUNICATION_FAILURE")
                            .contains("SocketTimeoutException")
                            .contains("estadoEnvio=INDETERMINADO")
                            .doesNotContain(destinatario)
                            .doesNotContain(token)
                            .doesNotContain(link)
                            .doesNotContain(credencial);
                });
    }
}
