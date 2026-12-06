/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.config;

import jakarta.mail.Session;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.eclipse.angus.mail.util.PropUtil;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.util.List;
import java.util.regex.Pattern;

@Configuration
public class MailSmtpConfig {

    public static final String PROP_CONNECTION_TIMEOUT = "spring.mail.properties.mail.smtp.connectiontimeout";
    public static final String PROP_READ_TIMEOUT = "spring.mail.properties.mail.smtp.timeout";
    public static final String PROP_WRITE_TIMEOUT = "spring.mail.properties.mail.smtp.writetimeout";

    static final String SESSION_CONNECTION_TIMEOUT = "mail.smtp.connectiontimeout";
    static final String SESSION_READ_TIMEOUT = "mail.smtp.timeout";
    static final String SESSION_WRITE_TIMEOUT = "mail.smtp.writetimeout";

    private static final List<String> TIMEOUT_KEYS = List.of(
            SESSION_CONNECTION_TIMEOUT,
            SESSION_READ_TIMEOUT,
            SESSION_WRITE_TIMEOUT
    );

    private static final Pattern CONTROLES = Pattern.compile("[\\r\\n\\p{Cntrl}]+");

    private final String configuredFrom;

    public MailSmtpConfig(
            Environment environment,
            @Value("${mail.from}") String mailFrom,
            ObjectProvider<JavaMailSender> mailSenderProvider) {
        this.configuredFrom = validateFromAddress(mailFrom);
        validateEnvironmentTimeouts(environment);
        validateSessionTimeouts(mailSenderProvider.getIfAvailable());
    }

    public String getConfiguredFrom() {
        return configuredFrom;
    }

    public static String validateFromAddress(String rawFrom) {
        if (rawFrom == null || rawFrom.isBlank()) {
            throw new IllegalStateException("Propriedade obrigatória mail.from ausente ou vazia.");
        }
        if (CONTROLES.matcher(rawFrom).find()) {
            throw new IllegalStateException("Propriedade mail.from contém caracteres de controle inválidos.");
        }
        InternetAddress[] parsed;
        try {
            parsed = InternetAddress.parse(rawFrom, true);
        } catch (AddressException ex) {
            throw new IllegalStateException("Propriedade mail.from inválida: formato de endereço rejeitado.");
        }
        if (parsed.length != 1 || parsed[0].isGroup()) {
            throw new IllegalStateException("Propriedade mail.from deve definir exatamente um endereço único.");
        }
        try {
            parsed[0].validate();
        } catch (AddressException ex) {
            throw new IllegalStateException("Propriedade mail.from inválida na validação de endereço.");
        }
        String addr = parsed[0].getAddress();
        if (addr == null || addr.isBlank()) {
            throw new IllegalStateException("Propriedade mail.from sem endereço de e-mail válido.");
        }
        for (int i = 0; i < addr.length(); i++) {
            if (Character.isWhitespace(addr.charAt(i))) {
                throw new IllegalStateException("Propriedade mail.from contém espaços inválidos no endereço.");
            }
        }
        int arroba = addr.indexOf('@');
        if (arroba <= 0 || arroba != addr.lastIndexOf('@') || arroba >= addr.length() - 1) {
            throw new IllegalStateException("Propriedade mail.from deve conter um único '@' com usuário e domínio.");
        }
        String dominio = addr.substring(arroba + 1);
        if (dominio.startsWith(".") || dominio.endsWith(".")) {
            throw new IllegalStateException("Propriedade mail.from possui domínio inválido.");
        }
        return addr;
    }

    public static int validatePositiveTimeoutMs(String propertyName, String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            throw new IllegalStateException("Propriedade de timeout SMTP ausente ou vazia: " + propertyName);
        }
        String trimmed = rawValue.trim();
        int parsed;
        try {
            parsed = Integer.parseInt(trimmed);
        } catch (NumberFormatException ex) {
            throw new IllegalStateException(
                    "Propriedade de timeout SMTP deve ser um inteiro positivo em ms (sem sufixo): " + propertyName);
        }
        if (parsed <= 0) {
            throw new IllegalStateException(
                    "Propriedade de timeout SMTP deve ser maior que zero: " + propertyName);
        }
        return parsed;
    }

    private static void validateEnvironmentTimeouts(Environment environment) {
        validatePositiveTimeoutMs(PROP_CONNECTION_TIMEOUT, environment.getProperty(PROP_CONNECTION_TIMEOUT));
        validatePositiveTimeoutMs(PROP_READ_TIMEOUT, environment.getProperty(PROP_READ_TIMEOUT));
        validatePositiveTimeoutMs(PROP_WRITE_TIMEOUT, environment.getProperty(PROP_WRITE_TIMEOUT));
    }

    private static void validateSessionTimeouts(JavaMailSender mailSender) {
        if (!(mailSender instanceof JavaMailSenderImpl impl)) {
            return;
        }
        Session session = impl.getSession();
        for (String key : TIMEOUT_KEYS) {
            Object raw = session.getProperties().get(key);
            if (raw == null) {
                throw new IllegalStateException("Sessão SMTP sem timeout configurado: " + key);
            }
            validatePositiveTimeoutMs(key, String.valueOf(raw));
            if (PropUtil.getIntSessionProperty(session, key, -1) <= 0) {
                throw new IllegalStateException("Sessão SMTP com timeout inválido: " + key);
            }
        }
    }
}
