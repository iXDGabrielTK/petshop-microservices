/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.config;

import jakarta.mail.Session;
import org.eclipse.angus.mail.util.PropUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.mail.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("MailSmtpConfig — Timeouts SMTP efetivos e validação fail-fast de mail.from")
class MailSmtpConfigTest {

    private ApplicationContextRunner baseRunner() {
        return new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class))
                .withUserConfiguration(MailSmtpConfig.class)
                .withPropertyValues(
                        "RABBITMQ_DEFAULT_USER=test",
                        "RABBITMQ_DEFAULT_PASS=test");
    }

    @Test
    @DisplayName("deve carregar timeouts padrão 5000ms inteiros e preservar auth e STARTTLS na sessão efetiva")
    void deveCarregarTimeoutsPadraoEPreservarAuthEStarttlsNaSessao() {
        baseRunner()
                .withPropertyValues("MAIL_FROM=no-reply@petshop.local")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(MailSmtpConfig.class);
                    assertThat(context).hasSingleBean(JavaMailSenderImpl.class);

                    MailSmtpConfig smtpConfig = context.getBean(MailSmtpConfig.class);
                    assertThat(smtpConfig.getConfiguredFrom()).isEqualTo("no-reply@petshop.local");

                    JavaMailSenderImpl sender = context.getBean(JavaMailSenderImpl.class);
                    Session session = sender.getSession();
                    assertThat(PropUtil.getIntSessionProperty(session, "mail.smtp.connectiontimeout", -1))
                            .isEqualTo(5000);
                    assertThat(PropUtil.getIntSessionProperty(session, "mail.smtp.timeout", -1))
                            .isEqualTo(5000);
                    assertThat(PropUtil.getIntSessionProperty(session, "mail.smtp.writetimeout", -1))
                            .isEqualTo(5000);
                    assertThat(session.getProperties().getProperty("mail.smtp.auth")).isEqualTo("true");
                    assertThat(session.getProperties().getProperty("mail.smtp.starttls.enable")).isEqualTo("true");
                });
    }

    @Test
    @DisplayName("deve bindar separadamente os três timeouts quando configurados com valores distintos")
    void deveBindarSeparadamenteOsTresTimeoutsDistintos() {
        baseRunner()
                .withPropertyValues(
                        "MAIL_FROM=no-reply@petshop.local",
                        "spring.mail.properties.mail.smtp.connectiontimeout=1200",
                        "spring.mail.properties.mail.smtp.timeout=800",
                        "spring.mail.properties.mail.smtp.writetimeout=1500")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JavaMailSenderImpl sender = context.getBean(JavaMailSenderImpl.class);
                    Session session = sender.getSession();
                    assertThat(PropUtil.getIntSessionProperty(session, "mail.smtp.connectiontimeout", -1))
                            .isEqualTo(1200);
                    assertThat(PropUtil.getIntSessionProperty(session, "mail.smtp.timeout", -1))
                            .isEqualTo(800);
                    assertThat(PropUtil.getIntSessionProperty(session, "mail.smtp.writetimeout", -1))
                            .isEqualTo(1500);
                });
    }

    @Test
    @DisplayName("deve falhar na subida do contexto quando MAIL_FROM estiver ausente")
    void deveFalharQuandoMailFromAusente() {
        baseRunner().run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "sem-arroba",
            "@dominio.test",
            "user@",
            "a@petshop.local,b@petshop.local",
            "grupo: a@petshop.local;",
            "no-reply@petshop.local\r\nBcc: x@y.test"
    })
    @DisplayName("deve falhar na subida do contexto quando mail.from for inválido")
    void deveFalharQuandoMailFromInvalido(String fromInvalido) {
        baseRunner()
                .withPropertyValues("mail.from=" + fromInvalido)
                .run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "no-reply@petshop.local",
            "PetShop <no-reply@petshop.local>"
    })
    @DisplayName("deve aceitar endereços válidos e únicos em mail.from")
    void deveAceitarMailFromValido(String fromValido) {
        baseRunner()
                .withPropertyValues("mail.from=" + fromValido)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(MailSmtpConfig.class).getConfiguredFrom())
                            .isEqualTo("no-reply@petshop.local");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"5000ms", "0", "-1", "abc"})
    @DisplayName("deve falhar na subida quando qualquer timeout SMTP for inválido ou tiver sufixo")
    void deveFalharQuandoQualquerTimeoutForInvalido(String valorInvalido) {
        for (String prop : new String[]{
                MailSmtpConfig.PROP_CONNECTION_TIMEOUT,
                MailSmtpConfig.PROP_READ_TIMEOUT,
                MailSmtpConfig.PROP_WRITE_TIMEOUT
        }) {
            baseRunner()
                    .withPropertyValues(
                            "MAIL_FROM=no-reply@petshop.local",
                            prop + "=" + valorInvalido)
                    .run(context -> assertThat(context).hasFailed());
        }
    }
}
