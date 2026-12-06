/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.service;

import mail.config.MailFailureClassification;
import mail.config.MailFailureClassification.SmtpFailureDetail;
import mail.config.MailFailureClassifier;
import mail.message.EstoqueBaixoMessage;
import mail.message.PasswordResetMessage;
import mail.model.ProcessedEvent;
import mail.repository.ProcessedEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.regex.Pattern;

@Service
public class EmailConsumer {

    @Value("${frontend.base-url}")
    private String frontendBaseUrl;

    @Value("${initial.admin.email}")
    private String adminEmail;

    @Value("${mail.from}")
    private String mailFrom;

    private static final Pattern CONTROLES = Pattern.compile("[\r\n\\p{Cntrl}]+");
    private final Logger logger = LoggerFactory.getLogger(EmailConsumer.class);
    private final JavaMailSender mailSender;
    private final ProcessedEventRepository processedEventRepository;
    private final MailFailureClassifier failureClassifier;

    public EmailConsumer(JavaMailSender mailSender, ProcessedEventRepository processedEventRepository) {
        this(mailSender, processedEventRepository, new MailFailureClassifier());
    }

    @Autowired
    public EmailConsumer(
            JavaMailSender mailSender,
            ProcessedEventRepository processedEventRepository,
            MailFailureClassifier failureClassifier) {
        this.mailSender = mailSender;
        this.processedEventRepository = processedEventRepository;
        this.failureClassifier = failureClassifier;
    }

    // --- LISTENER 1: RESET DE SENHA ---
    @Transactional
    @RabbitListener(queues = mail.config.RabbitMQConfig.QUEUE_NAME)
    public void receivePasswordResetMessage(PasswordResetMessage message) {
        validarResetSenha(message);
        if (isDuplicated(message.getEventId())) return;

        logger.info("Recebido pedido v{} de reset para: {}", message.getVersion(), mascararEmail(message.getEmail()));

        try {
            switch (message.getVersion()) {
                case 1:
                    processarResetSenhaV1(message);
                    break;
                case 2:
                    logger.warn("Versão 2 de Reset não implementada. Usando fallback V1.");
                    processarResetSenhaV1(message);
                    break;
                default:
                    logger.warn("Versão desconhecida {}. Tentando processar como reset de senha na V1.", message.getVersion());
                    processarResetSenhaV1(message);
            }

            markAsProcessed(message.getEventId(), "PASSWORD_RESET");
        } catch (Exception e) {
            registrarFalhaProcessamento("PASSWORD_RESET", message.getVersion(), message.getEventId(), e);
            throw e; // Nack para retry
        }
    }

    // --- LISTENER 2: ESTOQUE BAIXO ---
    @Transactional
    @RabbitListener(queues = mail.config.RabbitMQConfig.LOW_STOCK_QUEUE)
    public void receiveLowStockMessage(EstoqueBaixoMessage message) {
        validarEstoqueBaixo(message);
        if (isDuplicated(message.eventId())) return;

        logger.info("Recebido alerta v{} de estoque: {}", message.version(), sanitizar(message.nomeProduto()));

        try {
            switch (message.version()) {
                case 1:
                    processarEstoqueV1(message);
                    break;
                case 2:
                    logger.warn("Versão 2 ainda não implementada, usando fallback V1");
                    processarEstoqueV1(message);
                    break;
                default:
                    logger.warn("Versão desconhecida {}. Tentando processar como low stock na V1.", message.version());
                    processarEstoqueV1(message);
            }

            markAsProcessed(message.eventId(), "STOCK_LOW");
        } catch (Exception e) {
            registrarFalhaProcessamento("STOCK_LOW", message.version(), message.eventId(), e);
            throw e;
        }
    }

    private static void validarResetSenha(PasswordResetMessage message) {
        if (message == null) {
            throw new AmqpRejectAndDontRequeueException("Mensagem de reset de senha nula");
        }
        if (message.getEventId() == null || message.getEventId().isBlank()) {
            throw new AmqpRejectAndDontRequeueException("eventId obrigatório na mensagem de reset de senha");
        }
        if (!emailValido(message.getEmail())) {
            throw new AmqpRejectAndDontRequeueException("Destinatário inválido na mensagem de reset de senha");
        }
        if (message.getToken() == null || message.getToken().isBlank() || CONTROLES.matcher(message.getToken()).find()) {
            throw new AmqpRejectAndDontRequeueException("Token inválido na mensagem de reset de senha");
        }
    }

    private static void validarEstoqueBaixo(EstoqueBaixoMessage message) {
        if (message == null) {
            throw new AmqpRejectAndDontRequeueException("Mensagem de estoque baixo nula");
        }
        if (message.eventId() == null || message.eventId().isBlank()) {
            throw new AmqpRejectAndDontRequeueException("eventId obrigatório na mensagem de estoque baixo");
        }
        if (message.nomeProduto() == null || message.nomeProduto().isBlank()) {
            throw new AmqpRejectAndDontRequeueException("nomeProduto obrigatório na mensagem de estoque baixo");
        }
        if (message.estoqueAtual() == null) {
            throw new AmqpRejectAndDontRequeueException("estoqueAtual obrigatório na mensagem de estoque baixo");
        }
    }

    private static boolean emailValido(String email) {
        if (email == null || email.isBlank() || CONTROLES.matcher(email).find()) {
            return false;
        }
        for (int i = 0; i < email.length(); i++) {
            if (Character.isWhitespace(email.charAt(i))) {
                return false;
            }
        }
        int arroba = email.indexOf('@');
        return arroba > 0 && arroba == email.lastIndexOf('@') && arroba < email.length() - 1;
    }

    // --- MÉTODOS AUXILIARES ---

    private static String sanitizar(String nome) {
        return nome == null ? "" : CONTROLES.matcher(nome).replaceAll(" ");
    }

    private static String mascararEmail(String email) {
        if (email == null || CONTROLES.matcher(email).find()) return "***";
        int separador = email.indexOf('@');
        if (separador <= 0 || separador != email.lastIndexOf('@') || separador == email.length() - 1) return "***";
        String prefixo = separador == 1 ? "" : email.substring(0, 1);
        return prefixo + "***" + email.substring(separador);
    }

    private boolean isDuplicated(String eventId) {
        if (eventId != null && processedEventRepository.existsByEventId(eventId)) {
            logger.warn("♻️ Evento duplicado ignorado: {}", sanitizar(eventId));
            return true;
        }
        return false;
    }

    private void markAsProcessed(String eventId, String type) {
        if (eventId != null) {
            processedEventRepository.save(new ProcessedEvent(eventId, LocalDateTime.now(), type));
            logger.info("✅ Evento {} processado e salvo.", sanitizar(eventId));
        }
    }

    private void registrarFalhaProcessamento(String eventType, int version, String eventId, Exception e) {
        MailFailureClassification classification = failureClassifier.classify(e);
        if (classification.smtpDetail() == SmtpFailureDetail.AMBIGUOUS_COMMUNICATION_FAILURE) {
            logger.error(
                    "Falha ambígua de comunicação no processamento [tipo={}, v={}, eventId={}, categoria={}, detalhe={}, origem={}, causa={}, retryable={}, estadoEnvio=INDETERMINADO]",
                    eventType,
                    version,
                    sanitizar(eventId),
                    classification.category(),
                    classification.smtpDetail(),
                    classification.origin(),
                    classification.rootCauseType().getSimpleName(),
                    classification.retryable());
            return;
        }
        logger.error(
                "Falha ao processar evento [tipo={}, v={}, eventId={}, categoria={}, detalhe={}, origem={}, causa={}, retryable={}]",
                eventType,
                version,
                sanitizar(eventId),
                classification.category(),
                classification.smtpDetail(),
                classification.origin(),
                classification.rootCauseType().getSimpleName(),
                classification.retryable());
    }

    private void processarEstoqueV1(EstoqueBaixoMessage dados) {
        SimpleMailMessage email = new SimpleMailMessage();
        email.setFrom(mailFrom);
        email.setTo(adminEmail);
        String nomeProduto = sanitizar(dados.nomeProduto());
        email.setSubject("[v1] ALERTA: Estoque Baixo - " + nomeProduto);
        email.setText("Produto: " + nomeProduto + "\nEstoque Atual: " + dados.estoqueAtual());
        mailSender.send(email);
    }

    private void processarResetSenhaV1(PasswordResetMessage dados) {
        SimpleMailMessage email = new SimpleMailMessage();
        email.setFrom(mailFrom);
        email.setTo(dados.getEmail());
        email.setSubject("[v1] Recuperação de Senha - PetShop");

        String link = frontendBaseUrl + "/redefinir-senha?token=" + dados.getToken();

        email.setText("Olá " + sanitizar(dados.getNomeUsuario()) + ",\n\n" +
                "Recebemos um pedido para redefinir sua senha.\n" +
                "Clique no link abaixo (link válido por 30 minutos a partir da solicitação):\n\n" +
                link + "\n\n" +
                "Se não foi você, ignore este e-mail.");

        mailSender.send(email);
    }
}
