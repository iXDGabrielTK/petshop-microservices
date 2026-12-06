/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.config;

import org.aopalliance.aop.Advice;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.ImmediateAcknowledgeAmqpException;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.ConditionalRejectingErrorHandler;
import org.springframework.amqp.rabbit.support.ListenerExecutionFailedException;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.autoconfigure.amqp.RabbitRetryTemplateCustomizer;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.mail.MailSendException;
import org.springframework.retry.backoff.ExponentialBackOffPolicy;
import org.springframework.retry.interceptor.RetryOperationsInterceptor;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@DisplayName("RabbitMQConfig — Configuração de Filas, DLQs e Estratégia Fatal (mail-service)")
class RabbitMQConfigTest {

    private final RabbitMQConfig config = new RabbitMQConfig();

    @Test
    @DisplayName("lowStockQueue deve declarar argumentos de Dead Letter Exchange e Routing Key")
    void lowStockQueueDeveDefinirArgumentosDeDlq() {
        Queue queue = config.lowStockQueue();

        assertThat(queue.getName()).isEqualTo(RabbitMQConfig.LOW_STOCK_QUEUE);
        assertThat(queue.isDurable()).isTrue();
        assertThat(queue.getArguments())
                .containsEntry("x-dead-letter-exchange", RabbitMQConfig.LOW_STOCK_DLQ_EXCHANGE_NAME)
                .containsEntry("x-dead-letter-routing-key", RabbitMQConfig.LOW_STOCK_DLQ_ROUTING_KEY);

        Queue dlq = config.lowStockDlqQueue();
        TopicExchange dlqExchange = config.lowStockDlqExchange();
        Binding dlqBinding = config.lowStockDlqBinding();

        assertThat(dlq.getName()).isEqualTo(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME);
        assertThat(dlq.isDurable()).isTrue();
        assertThat(dlqExchange.getName()).isEqualTo(RabbitMQConfig.LOW_STOCK_DLQ_EXCHANGE_NAME);
        assertThat(dlqBinding.getDestination()).isEqualTo(RabbitMQConfig.LOW_STOCK_DLQ_QUEUE_NAME);
        assertThat(dlqBinding.getExchange()).isEqualTo(RabbitMQConfig.LOW_STOCK_DLQ_EXCHANGE_NAME);
        assertThat(dlqBinding.getRoutingKey()).isEqualTo(RabbitMQConfig.LOW_STOCK_DLQ_ROUTING_KEY);
    }

    @Test
    @DisplayName("passwordResetQueue deve manter configuração de DLQ")
    void passwordResetQueueDeveDefinirArgumentosDeDlq() {
        Queue queue = config.passwordResetQueue();

        assertThat(queue.getName()).isEqualTo(RabbitMQConfig.QUEUE_NAME);
        assertThat(queue.isDurable()).isTrue();
        assertThat(queue.getArguments())
                .containsEntry("x-dead-letter-exchange", RabbitMQConfig.DLQ_EXCHANGE_NAME)
                .containsEntry("x-dead-letter-routing-key", RabbitMQConfig.DLQ_ROUTING_KEY);
    }

    @Test
    @DisplayName("MyFatalExceptionStrategy deve classificar IllegalArgumentException e NullPointerException como fatais")
    void fatalExceptionStrategyDeveClassificarExcecoesFataisETransitorias() {
        RabbitMQConfig.MyFatalExceptionStrategy strategy = new RabbitMQConfig.MyFatalExceptionStrategy();
        ReflectionTestUtils.setField(strategy, "logger", org.apache.commons.logging.LogFactory.getLog(RabbitMQConfig.class));

        ListenerExecutionFailedException fatalIae = new ListenerExecutionFailedException(
                "falha", new IllegalArgumentException("payload inválido"));
        ListenerExecutionFailedException fatalNpe = new ListenerExecutionFailedException(
                "falha", new NullPointerException("campo nulo"));
        ListenerExecutionFailedException transitoria = new ListenerExecutionFailedException(
                "falha", new IllegalStateException("smtp indisponível"));

        assertThat(strategy.isFatal(fatalIae)).isTrue();
        assertThat(strategy.isFatal(fatalNpe)).isTrue();
        assertThat(strategy.isFatal(transitoria)).isFalse();
    }

    @Test
    @DisplayName("rabbitListenerContainerFactory deve manter cadeia única de retry stateless e defaultRequeueRejected=false")
    void rabbitListenerContainerFactoryDeveConfigurarCadeiaUnicaDeRetryStatelessEDefaultRequeueFalse() {
        RabbitProperties properties = new RabbitProperties();
        RabbitProperties.SimpleContainer simple = properties.getListener().getSimple();
        simple.setDefaultRequeueRejected(false);
        simple.getRetry().setEnabled(true);
        simple.getRetry().setStateless(true);
        simple.getRetry().setMaxAttempts(3);
        simple.getRetry().setInitialInterval(Duration.ofMillis(1000));
        simple.getRetry().setMultiplier(2.0);
        simple.getRetry().setMaxInterval(Duration.ofMillis(10000));

        MailFailureClassifier classifier = config.mailFailureClassifier();
        RabbitRetryTemplateCustomizer customizer = config.mailListenerRetryTemplateCustomizer(properties, classifier);

        SimpleRabbitListenerContainerFactoryConfigurer configurer =
                new SimpleRabbitListenerContainerFactoryConfigurer(properties);
        ReflectionTestUtils.invokeMethod(configurer, "setMessageRecoverer", config.messageRecoverer());
        ReflectionTestUtils.invokeMethod(configurer, "setRetryTemplateCustomizers", List.of(customizer));

        SimpleRabbitListenerContainerFactory factory = config.rabbitListenerContainerFactory(
                mock(ConnectionFactory.class),
                configurer,
                config.errorHandler(classifier));

        Advice[] adviceChain = (Advice[]) ReflectionTestUtils.getField(factory, "adviceChain");
        assertThat(adviceChain).hasSize(1);
        assertThat(adviceChain[0]).isInstanceOf(RetryOperationsInterceptor.class);

        Boolean defaultRequeueRejected = (Boolean) ReflectionTestUtils.getField(factory, "defaultRequeueRejected");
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
        assertThat(exp.getMaxInterval()).isGreaterThanOrEqualTo(2000L);
    }

    @Test
    @DisplayName("errorHandler deve proteger contra ciclos com x-death em falhas fatais e permitir rejeição do recoverer")
    void errorHandlerDeveProtegerContraCiclosXDeathMasPermitirRejeicaoDoRecoverer() {
        ConditionalRejectingErrorHandler errorHandler =
                (ConditionalRejectingErrorHandler) config.errorHandler(config.mailFailureClassifier());

        Message msgSemXDeath = MessageBuilder.withBody("{}".getBytes(StandardCharsets.UTF_8)).build();
        Message msgComXDeath = MessageBuilder.withBody("{}".getBytes(StandardCharsets.UTF_8))
                .setHeader("x-death", List.of(Map.of(
                        "reason", "rejected",
                        "count", 1L,
                        "queue", RabbitMQConfig.QUEUE_NAME)))
                .build();

        ListenerExecutionFailedException fatalSemXDeath = new ListenerExecutionFailedException(
                "falha", new IllegalArgumentException("invalido"), msgSemXDeath);
        assertThatThrownBy(() -> errorHandler.handleError(fatalSemXDeath))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);

        ListenerExecutionFailedException fatalComXDeath = new ListenerExecutionFailedException(
                "falha", new IllegalArgumentException("invalido"), msgComXDeath);
        assertThatThrownBy(() -> errorHandler.handleError(fatalComXDeath))
                .isInstanceOf(ImmediateAcknowledgeAmqpException.class);

        ListenerExecutionFailedException esgotadoComXDeath = new ListenerExecutionFailedException(
                "Retry Policy Exhausted",
                new AmqpRejectAndDontRequeueException(new MailSendException("smtp fora")),
                msgComXDeath);
        assertThatCode(() -> errorHandler.handleError(esgotadoComXDeath)).doesNotThrowAnyException();
    }
}
