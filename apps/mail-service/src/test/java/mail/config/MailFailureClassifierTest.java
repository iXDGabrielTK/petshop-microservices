/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.config;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import jakarta.mail.Address;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import mail.config.MailFailureClassification.FailureCategory;
import mail.config.MailFailureClassification.FailureOrigin;
import mail.config.MailFailureClassification.SmtpFailureDetail;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException;
import org.eclipse.angus.mail.util.MailConnectException;
import org.eclipse.angus.mail.util.SocketConnectException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.retry.RejectAndDontRequeueRecoverer;
import org.springframework.amqp.rabbit.support.ListenerExecutionFailedException;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.MethodParameter;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.MailSendException;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.messaging.handler.annotation.support.MethodArgumentNotValidException;
import org.springframework.messaging.handler.annotation.support.MethodArgumentTypeMismatchException;
import org.springframework.messaging.handler.invocation.MethodArgumentResolutionException;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.retry.RetryContext;
import org.springframework.retry.backoff.ExponentialBackOffPolicy;
import org.springframework.retry.interceptor.RetryOperationsInterceptor;
import org.springframework.retry.support.RetrySynchronizationManager;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import java.io.EOFException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.UndeclaredThrowableException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("MailFailureClassifier & MailListenerRetryPolicy")
class MailFailureClassifierTest {

    private final MailFailureClassifier classifier = new MailFailureClassifier();

    @Test
    @DisplayName("deve manter a mesma decisão para causas simples e envolvidas por wrappers do container")
    void devePreservarDecisaoEntreCausaSimplesEWrappers() {
        List<Throwable> causas = List.of(
                new AmqpRejectAndDontRequeueException("payload invalido"),
                new org.springframework.amqp.support.converter.MessageConversionException("json invalido"),
                new MailParseException("endereco invalido"),
                new MailSendException("smtp indisponivel"),
                new DataAccessResourceFailureException("postgres indisponivel"),
                new IllegalArgumentException("argumento invalido"),
                new NullPointerException("npe interno"),
                new IllegalStateException("estado temporario"));

        for (Throwable causa : causas) {
            MailFailureClassification direta = classifier.classify(causa);
            MailFailureClassification viaListener = classifier.classify(
                    new ListenerExecutionFailedException("listener", causa));
            MailFailureClassification viaMessaging = classifier.classify(
                    new ListenerExecutionFailedException("listener", new MessagingException("msg", causa)));
            MailFailureClassification viaUndeclared = classifier.classify(
                    new ListenerExecutionFailedException("listener", new UndeclaredThrowableException(causa)));
            MailFailureClassification viaInvocation = classifier.classify(
                    new ListenerExecutionFailedException("listener", new InvocationTargetException(causa)));

            assertThat(viaListener).isEqualTo(direta);
            assertThat(viaMessaging).isEqualTo(direta);
            assertThat(viaUndeclared).isEqualTo(direta);
            assertThat(viaInvocation).isEqualTo(direta);
        }
    }

    @Test
    @DisplayName("deve classificar conversao, resolucao de argumento e validacao AMQP como falhas terminais de contrato")
    void deveClassificarFalhasDeConversaoEValidacaoComoContratoTerminal() throws Exception {
        Method metodoDummy = String.class.getMethod("length");
        MethodParameter param = new MethodParameter(metodoDummy, -1);
        org.springframework.messaging.Message<String> springMsg = MessageBuilder.withPayload("payload").build();

        List<Throwable> falhasContrato = List.of(
                new AmqpRejectAndDontRequeueException("eventId obrigatorio"),
                new RuntimeException("wrapper generico", new AmqpRejectAndDontRequeueException("validacao")),
                new org.springframework.amqp.support.converter.MessageConversionException("amqp conv"),
                new MessageConversionException("spring msg conv"),
                new MethodArgumentResolutionException(springMsg, param, "arg resolution"),
                new MethodArgumentNotValidException(springMsg, param),
                new MethodArgumentTypeMismatchException(springMsg, param, "type mismatch"),
                new JsonParseException((JsonParser) null, "json malformado"));

        for (Throwable falha : falhasContrato) {
            MailFailureClassification resultado = classifier.classify(
                    new ListenerExecutionFailedException("falha", falha));
            assertThat(resultado.category()).isEqualTo(FailureCategory.CONTRACT);
            assertThat(resultado.retryable()).isFalse();
            assertThat(resultado.isTerminal()).isTrue();
        }
    }

    @Test
    @DisplayName("deve preservar origem interna em NPE e distinguir IllegalArgumentException de conversao vs aplicacao")
    void deveDistinguirOrigemDeNpeEIllegalArgument() {
        NullPointerException npe = new NullPointerException("bug interno");
        MailFailureClassification classNpe = classifier.classify(new ListenerExecutionFailedException("falha", npe));
        assertThat(classNpe.category()).isEqualTo(FailureCategory.INTERNAL);
        assertThat(classNpe.origin()).isEqualTo(FailureOrigin.APPLICATION_CODE);
        assertThat(classNpe.retryable()).isFalse();

        NullPointerException npeEmConversor = new NullPointerException("npe no conversor");
        npeEmConversor.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.fasterxml.jackson.databind.ObjectMapper", "readValue", "ObjectMapper.java", 42)
        });
        MailFailureClassification classNpeConversor = classifier.classify(
                new ListenerExecutionFailedException("falha", npeEmConversor));
        assertThat(classNpeConversor.category()).isEqualTo(FailureCategory.INTERNAL);
        assertThat(classNpeConversor.retryable()).isFalse();

        IllegalArgumentException iaeApp = new IllegalArgumentException("estado invalido no codigo");
        MailFailureClassification classIaeApp = classifier.classify(new ListenerExecutionFailedException("falha", iaeApp));
        assertThat(classIaeApp.category()).isEqualTo(FailureCategory.INTERNAL);
        assertThat(classIaeApp.origin()).isEqualTo(FailureOrigin.APPLICATION_CODE);
        assertThat(classIaeApp.retryable()).isFalse();

        IllegalArgumentException iaeConversor = new IllegalArgumentException("valor invalido no jackson");
        iaeConversor.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.fasterxml.jackson.databind.DeserializationContext", "report", "DeserializationContext.java", 10)
        });
        MailFailureClassification classIaeConversor = classifier.classify(
                new ListenerExecutionFailedException("falha", iaeConversor));
        assertThat(classIaeConversor.category()).isEqualTo(FailureCategory.CONTRACT);
        assertThat(classIaeConversor.origin()).isEqualTo(FailureOrigin.CONVERSION_ADAPTER);
        assertThat(classIaeConversor.retryable()).isFalse();

        MailFailureClassification iaeSobConversao = classifier.classify(
                new org.springframework.amqp.support.converter.MessageConversionException(
                        "falha de conversao", new IllegalArgumentException("enum invalido")));
        assertThat(iaeSobConversao.category()).isEqualTo(FailureCategory.CONTRACT);
        assertThat(iaeSobConversao.origin()).isEqualTo(FailureOrigin.CONVERSION_ADAPTER);
        assertThat(iaeSobConversao.retryable()).isFalse();
    }

    @Test
    @DisplayName("deve classificar rejeicoes SMTP permanentes como terminais e transitórias/timeout como elegiveis a retry")
    void deveClassificarFalhasSmtpPermanentesETransitorias() throws Exception {
        InternetAddress dest = new InternetAddress("cliente@example.test");
        InternetAddress from = new InternetAddress("no-reply@petshop.local");

        List<Throwable> permanentes = List.of(
                new MailParseException("email malformado"),
                new MailPreparationException("preparacao falhou"),
                new AddressException("endereco invalido"),
                new MailSendException(Map.of(
                        new Object(),
                        new SMTPSendFailedException("RCPT TO", 550, "550 User unknown", null, null, null, null))),
                new MailSendException(Map.of(
                        new Object(),
                        new SMTPAddressFailedException(dest, "RCPT TO", 550, "550 Mailbox unavailable"))),
                new MailSendException(Map.of(
                        new Object(),
                        new SMTPSenderFailedException(from, "MAIL FROM", 553, "553 Sender rejected"))),
                new MailSendException(Map.of(
                        new Object(),
                        new SendFailedException("invalid", null, new Address[0], new Address[0], new Address[]{dest}))));

        for (Throwable falha : permanentes) {
            MailFailureClassification resultado = classifier.classify(falha);
            assertThat(resultado.category()).isEqualTo(FailureCategory.SMTP_PERMANENT);
            assertThat(resultado.origin()).isEqualTo(FailureOrigin.SMTP_TRANSPORT);
            assertThat(resultado.retryable()).isFalse();
        }

        List<Throwable> transitorias = List.of(
                new MailSendException(Map.of(
                        new Object(),
                        new SMTPSendFailedException("DATA", 421, "421 Try again later", null, null, null, null))),
                new MailSendException(Map.of(
                        new Object(),
                        new SMTPAddressFailedException(dest, "RCPT TO", 451, "451 Requested action aborted"))),
                new MailSendException("timeout leitura", new SocketTimeoutException("Read timed out")),
                new MailSendException("conexao recusada", new ConnectException("Connection refused")),
                new MailSendException("smtp indisponivel"),
                new MailAuthenticationException("credencial temporariamente recusada"));

        for (Throwable falha : transitorias) {
            MailFailureClassification resultado = classifier.classify(falha);
            assertThat(resultado.category()).isEqualTo(FailureCategory.SMTP_TRANSIENT);
            assertThat(resultado.origin()).isEqualTo(FailureOrigin.SMTP_TRANSPORT);
            assertThat(resultado.retryable()).isTrue();
        }
    }

    @Test
    @DisplayName("deve classificar indisponibilidade transitoria de PostgreSQL/JDBC e fallback IllegalStateException para retry")
    void deveClassificarFalhasTransitoriasDeBancoEFallback() {
        List<Throwable> bancoTransitorio = List.of(
                new DataAccessResourceFailureException("conexao recusada"),
                new TransientDataAccessResourceException("recurso temporario"),
                new QueryTimeoutException("query timeout"),
                new CannotCreateTransactionException("pool esgotado"),
                new TransactionSystemException("erro no commit"),
                new CannotGetJdbcConnectionException("sem conexao jdbc"),
                new SQLTransientConnectionException("sql transient"),
                new SQLRecoverableException("sql recoverable"),
                new RuntimeException("wrapper", new SQLException("connection failure", "08006")),
                new RuntimeException("wrapper", new SQLException("deadlock detected", "40P01")));

        for (Throwable falha : bancoTransitorio) {
            MailFailureClassification resultado = classifier.classify(
                    new ListenerExecutionFailedException("falha", falha));
            assertThat(resultado.category()).isEqualTo(FailureCategory.DATABASE_TRANSIENT);
            assertThat(resultado.origin()).isEqualTo(FailureOrigin.DATABASE);
            assertThat(resultado.retryable()).isTrue();
        }

        MailFailureClassification fallback = classifier.classify(
                new ListenerExecutionFailedException("falha", new IllegalStateException("smtp indisponivel")));
        assertThat(fallback.category()).isEqualTo(FailureCategory.TRANSIENT);
        assertThat(fallback.origin()).isEqualTo(FailureOrigin.UNKNOWN);
        assertThat(fallback.retryable()).isTrue();
    }

    @Test
    @DisplayName("politica de retry deve executar 3 tentativas com backoff 1s e 2s e rejeitar no esgotamento")
    void politicaDeRetryDeveExecutar3TentativasComBackoff1sE2sERejeitarNoEsgotamento() {
        List<Long> sleeps = new ArrayList<>();
        Message amqpMsg = org.springframework.amqp.core.MessageBuilder
                .withBody("{}".getBytes(StandardCharsets.UTF_8))
                .build();
        AtomicInteger tentativas = new AtomicInteger();

        ListenerDelegate proxy = criarProxyComSleeperObservavel(sleeps, new RejectAndDontRequeueRecoverer(), () -> {
            tentativas.incrementAndGet();
            throw new ListenerExecutionFailedException("falha smtp", new MailSendException("smtp fora"));
        });

        assertThatThrownBy(() -> proxy.invoke(null, amqpMsg))
                .isInstanceOf(ListenerExecutionFailedException.class)
                .hasCauseInstanceOf(AmqpRejectAndDontRequeueException.class);

        assertThat(tentativas.get()).isEqualTo(3);
        assertThat(sleeps).containsExactly(1000L, 2000L);
    }

    @Test
    @DisplayName("politica de retry deve recuperar na terceira tentativa apos falhas nas duas primeiras")
    void politicaDeRetryDeveRecuperarNaTerceiraTentativa() throws Throwable {
        List<Long> sleeps = new ArrayList<>();
        Message amqpMsg = org.springframework.amqp.core.MessageBuilder
                .withBody("{}".getBytes(StandardCharsets.UTF_8))
                .build();
        AtomicInteger tentativas = new AtomicInteger();

        ListenerDelegate proxy = criarProxyComSleeperObservavel(sleeps, new RejectAndDontRequeueRecoverer(), () -> {
            int n = tentativas.incrementAndGet();
            if (n < 3) {
                throw new ListenerExecutionFailedException("falha smtp #" + n, new MailSendException("smtp fora"));
            }
            return "ok";
        });

        Object resultado = proxy.invoke(null, amqpMsg);

        assertThat(resultado).isEqualTo("ok");
        assertThat(tentativas.get()).isEqualTo(3);
        assertThat(sleeps).containsExactly(1000L, 2000L);
    }

    @Test
    @DisplayName("politica de retry nao deve repetir nem aplicar backoff ou recoverer em falhas terminais")
    void politicaDeRetryNaoDeveRepetirNemAcionarRecovererEmFalhasTerminais() {
        List<Throwable> terminais = List.of(
                new ListenerExecutionFailedException("validacao", new AmqpRejectAndDontRequeueException("invalido")),
                new ListenerExecutionFailedException("conversao",
                        new org.springframework.amqp.support.converter.MessageConversionException("malformado")),
                new ListenerExecutionFailedException("smtp 550", new MailSendException(Map.of(
                        new Object(),
                        new SMTPSendFailedException("RCPT TO", 550, "550 User unknown", null, null, null, null)))),
                new ListenerExecutionFailedException("iae", new IllegalArgumentException("bug")),
                new ListenerExecutionFailedException("npe", new NullPointerException("bug")));

        for (Throwable terminal : terminais) {
            List<Long> sleeps = new ArrayList<>();
            AtomicInteger recovererCalls = new AtomicInteger();
            AtomicInteger tentativas = new AtomicInteger();
            Message amqpMsg = org.springframework.amqp.core.MessageBuilder
                    .withBody("{}".getBytes(StandardCharsets.UTF_8))
                    .build();

            ListenerDelegate proxy = criarProxyComSleeperObservavel(
                    sleeps,
                    (message, cause) -> {
                        recovererCalls.incrementAndGet();
                        new RejectAndDontRequeueRecoverer().recover(message, cause);
                    },
                    () -> {
                        tentativas.incrementAndGet();
                        throw terminal;
                    });

            assertThatThrownBy(() -> proxy.invoke(null, amqpMsg)).isSameAs(terminal);
            assertThat(tentativas.get()).isEqualTo(1);
            assertThat(sleeps).isEmpty();
            assertThat(recovererCalls.get()).isZero();
        }

        MailListenerRetryPolicy policy = new MailListenerRetryPolicy(3, classifier);
        RetryContext ctx = policy.open(null);
        try {
            RetrySynchronizationManager.register(ctx);
            policy.registerThrowable(ctx, new ListenerExecutionFailedException("falha", new IllegalArgumentException("iae")));
            assertThat(ctx.getAttribute(RetryContext.NO_RECOVERY)).isEqualTo(Boolean.TRUE);
            assertThat(policy.canRetry(ctx)).isFalse();
        } finally {
            RetrySynchronizationManager.clear();
        }
    }

    @Test
    @DisplayName("deve distinguir detalhe SMTP entre rejeicao explicita, autenticacao, conexao previa e falha ambigua")
    void deveDistinguirSmtpFailureDetailEntreRejeicoesAutenticacaoConexaoEAmbiguidade() throws Exception {
        InternetAddress dest = new InternetAddress("cliente@example.test");

        MailFailureClassification perm550 = classifier.classify(new MailSendException(Map.of(
                new Object(),
                new SMTPSendFailedException("RCPT TO", 550, "550 User unknown", null, null, null, null))));
        assertThat(perm550.category()).isEqualTo(FailureCategory.SMTP_PERMANENT);
        assertThat(perm550.smtpDetail()).isEqualTo(SmtpFailureDetail.EXPLICIT_REJECTION_PERMANENT);

        MailFailureClassification trans451 = classifier.classify(new MailSendException(Map.of(
                new Object(),
                new SMTPAddressFailedException(dest, "RCPT TO", 451, "451 Try again"))));
        assertThat(trans451.category()).isEqualTo(FailureCategory.SMTP_TRANSIENT);
        assertThat(trans451.smtpDetail()).isEqualTo(SmtpFailureDetail.EXPLICIT_REJECTION_TRANSIENT);

        SendFailedException sendFailedWrapping451 = new SendFailedException(
                "wrapped",
                new SMTPAddressFailedException(dest, "RCPT TO", 451, "451 Try again"),
                new Address[0],
                new Address[0],
                new Address[]{dest});
        MailFailureClassification wrapped451 = classifier.classify(
                new MailSendException(Map.of(new Object(), sendFailedWrapping451)));
        assertThat(wrapped451.category()).isEqualTo(FailureCategory.SMTP_TRANSIENT);
        assertThat(wrapped451.smtpDetail()).isEqualTo(SmtpFailureDetail.EXPLICIT_REJECTION_TRANSIENT);

        MailFailureClassification authSpring = classifier.classify(
                new MailAuthenticationException("bad credentials"));
        assertThat(authSpring.category()).isEqualTo(FailureCategory.SMTP_TRANSIENT);
        assertThat(authSpring.smtpDetail()).isEqualTo(SmtpFailureDetail.AUTHENTICATION_OR_CONFIG_ERROR);

        MailFailureClassification authJakarta = classifier.classify(
                new MailSendException("auth", new AuthenticationFailedException("535 auth failed")));
        assertThat(authJakarta.category()).isEqualTo(FailureCategory.SMTP_TRANSIENT);
        assertThat(authJakarta.smtpDetail()).isEqualTo(SmtpFailureDetail.AUTHENTICATION_OR_CONFIG_ERROR);

        MailFailureClassification mailConnect = classifier.classify(new MailSendException(
                "connect failed",
                new MailConnectException(new SocketConnectException(
                        "connect", new ConnectException("Connection refused"), "127.0.0.1", 1025, 500))));
        assertThat(mailConnect.category()).isEqualTo(FailureCategory.SMTP_TRANSIENT);
        assertThat(mailConnect.smtpDetail()).isEqualTo(SmtpFailureDetail.CONNECTION_ERROR_BEFORE_TRANSMISSION);

        MailFailureClassification mailConnectTimeout = classifier.classify(new MailSendException(
                "connect timed out",
                new MailConnectException(new SocketConnectException(
                        "connect", new SocketTimeoutException("connect timed out"), "127.0.0.1", 1025, 500))));
        assertThat(mailConnectTimeout.category()).isEqualTo(FailureCategory.SMTP_TRANSIENT);
        assertThat(mailConnectTimeout.smtpDetail()).isEqualTo(SmtpFailureDetail.CONNECTION_ERROR_BEFORE_TRANSMISSION);

        MailFailureClassification readTimeout = classifier.classify(
                new MailSendException("read timeout", new SocketTimeoutException("Read timed out")));
        assertThat(readTimeout.category()).isEqualTo(FailureCategory.SMTP_TRANSIENT);
        assertThat(readTimeout.smtpDetail()).isEqualTo(SmtpFailureDetail.AMBIGUOUS_COMMUNICATION_FAILURE);

        MailFailureClassification eof = classifier.classify(
                new MailSendException("eof", new EOFException("EOF on socket")));
        assertThat(eof.category()).isEqualTo(FailureCategory.SMTP_TRANSIENT);
        assertThat(eof.smtpDetail()).isEqualTo(SmtpFailureDetail.AMBIGUOUS_COMMUNICATION_FAILURE);
    }

    private ListenerDelegate criarProxyComSleeperObservavel(
            List<Long> sleeps,
            org.springframework.amqp.rabbit.retry.MessageRecoverer recoverer,
            InvocationBody body) {
        RetryOperationsInterceptor interceptor = RetryInterceptorBuilder.stateless()
                .retryOperations(criarRetryTemplate(sleeps))
                .recoverer(recoverer)
                .build();
        ProxyFactory pf = new ProxyFactory((ListenerDelegate) (ch, m) -> body.run());
        pf.addAdvice(interceptor);
        return (ListenerDelegate) pf.getProxy();
    }

    private RetryTemplate criarRetryTemplate(List<Long> sleeps) {
        ExponentialBackOffPolicy backOff = new ExponentialBackOffPolicy();
        backOff.setInitialInterval(1000L);
        backOff.setMultiplier(2.0);
        backOff.setMaxInterval(10000L);
        backOff.setSleeper(sleeps::add);

        RetryTemplate template = new RetryTemplate();
        template.setRetryPolicy(new MailListenerRetryPolicy(3, classifier));
        template.setBackOffPolicy(backOff);
        return template;
    }

    @FunctionalInterface
    private interface InvocationBody {
        Object run() throws Throwable;
    }

    public interface ListenerDelegate {
        Object invoke(Object channel, Message message) throws Throwable;
    }
}
