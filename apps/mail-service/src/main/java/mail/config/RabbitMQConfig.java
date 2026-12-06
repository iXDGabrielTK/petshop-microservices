/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.config;

import org.jspecify.annotations.NonNull;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.ConditionalRejectingErrorHandler;
import org.springframework.amqp.rabbit.retry.MessageRecoverer;
import org.springframework.amqp.rabbit.retry.RejectAndDontRequeueRecoverer;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.autoconfigure.amqp.RabbitRetryTemplateCustomizer;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.ErrorHandler;

import java.util.Objects;

@Configuration
public class RabbitMQConfig {

    public static final String EXCHANGER_NAME = "auth.v1.events";
    public static final String ROUTING_KEY = "auth.password.reset";
    public static final String QUEUE_NAME = "auth.v1.password-reset.send-email";

    public static final String DLQ_EXCHANGE_NAME = "auth.v1.events.dlx";
    public static final String DLQ_QUEUE_NAME = "auth.v1.password-reset.send-email.dlq";
    public static final String DLQ_ROUTING_KEY = "auth.password.reset.dlq";

    public static final String INVENTORY_EXCHANGE = "inventory.v1.events";
    public static final String LOW_STOCK_QUEUE = "inventory.v1.low-stock.send-email";
    public static final String LOW_STOCK_ROUTING_KEY = "inventory.stock.low";

    public static final String LOW_STOCK_DLQ_EXCHANGE_NAME = "inventory.v1.events.dlx";
    public static final String LOW_STOCK_DLQ_QUEUE_NAME = "inventory.v1.low-stock.send-email.dlq";
    public static final String LOW_STOCK_DLQ_ROUTING_KEY = "inventory.stock.low.dlq";

    @Bean
    public Queue dlqQueue() {
        return QueueBuilder.durable(DLQ_QUEUE_NAME).build();
    }

    @Bean
    public TopicExchange dlqExchange() {
        return new TopicExchange(DLQ_EXCHANGE_NAME);
    }

    @Bean
    public Binding dlqBinding() {
        return BindingBuilder.bind(dlqQueue()).to(dlqExchange()).with(DLQ_ROUTING_KEY);
    }

    @Bean
    public TopicExchange authExchange() {
        return new TopicExchange(EXCHANGER_NAME);
    }

    @Bean
    public TopicExchange inventoryExchange() {
        return new TopicExchange(INVENTORY_EXCHANGE);
    }

    @Bean
    public Queue lowStockDlqQueue() {
        return QueueBuilder.durable(LOW_STOCK_DLQ_QUEUE_NAME).build();
    }

    @Bean
    public TopicExchange lowStockDlqExchange() {
        return new TopicExchange(LOW_STOCK_DLQ_EXCHANGE_NAME);
    }

    @Bean
    public Binding lowStockDlqBinding() {
        return BindingBuilder.bind(lowStockDlqQueue()).to(lowStockDlqExchange()).with(LOW_STOCK_DLQ_ROUTING_KEY);
    }

    @Bean
    public Queue lowStockQueue() {
        return QueueBuilder.durable(LOW_STOCK_QUEUE)
                .withArgument("x-dead-letter-exchange", LOW_STOCK_DLQ_EXCHANGE_NAME)
                .withArgument("x-dead-letter-routing-key", LOW_STOCK_DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Binding lowStockBinding() {
        return BindingBuilder.bind(lowStockQueue())
                .to(inventoryExchange())
                .with(LOW_STOCK_ROUTING_KEY);
    }

    @Bean
    public Queue passwordResetQueue() {
        return QueueBuilder.durable(QUEUE_NAME)
                .withArgument("x-dead-letter-exchange", DLQ_EXCHANGE_NAME)
                .withArgument("x-dead-letter-routing-key", DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Binding binding() {
        return BindingBuilder.bind(passwordResetQueue()).to(authExchange()).with(ROUTING_KEY);
    }

    @Bean
    public MessageConverter messageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    @Bean
    public MailFailureClassifier mailFailureClassifier() {
        return new MailFailureClassifier();
    }

    @Bean
    public MessageRecoverer messageRecoverer() {
        return new RejectAndDontRequeueRecoverer();
    }

    @Bean
    public RabbitRetryTemplateCustomizer mailListenerRetryTemplateCustomizer(
            RabbitProperties rabbitProperties,
            MailFailureClassifier failureClassifier) {
        return (target, retryTemplate) -> {
            if (target != RabbitRetryTemplateCustomizer.Target.LISTENER) {
                return;
            }
            int configuredMaxAttempts = rabbitProperties.getListener().getSimple().getRetry().getMaxAttempts();
            int maxAttempts = configuredMaxAttempts > 0 ? configuredMaxAttempts : 3;
            retryTemplate.setRetryPolicy(new MailListenerRetryPolicy(maxAttempts, failureClassifier));
        };
    }

    // Configuração do listener com tratamento de erros personalizado
    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory,
            SimpleRabbitListenerContainerFactoryConfigurer configurer,
            ErrorHandler errorHandler) {

        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);

        factory.setDefaultRequeueRejected(false);
        factory.setErrorHandler(errorHandler);

        return factory;
    }

    @Bean
    public ErrorHandler errorHandler(MailFailureClassifier failureClassifier) {
        return new ConditionalRejectingErrorHandler(new MyFatalExceptionStrategy(failureClassifier));
    }

    // Classe personalizada para definir quais exceções são fatais
    public static class MyFatalExceptionStrategy extends ConditionalRejectingErrorHandler.DefaultExceptionStrategy {

        private final MailFailureClassifier classifier;

        public MyFatalExceptionStrategy() {
            this(new MailFailureClassifier());
        }

        public MyFatalExceptionStrategy(MailFailureClassifier classifier) {
            this.classifier = Objects.requireNonNull(classifier, "classifier nao pode ser nulo");
        }

        @Override
        public boolean isFatal(@NonNull Throwable t) {
            MailFailureClassification classification = classifier.classify(t);
            String detailSuffix = classification.smtpDetail() != MailFailureClassification.SmtpFailureDetail.NONE
                    ? ", detalhe=" + classification.smtpDetail()
                    : "";
            if (super.isFatal(t) || classification.isTerminal()) {
                logger.error("Erro Fatal no Listener [categoria="
                        + classification.category()
                        + detailSuffix
                        + ", origem="
                        + classification.origin()
                        + ", causa="
                        + classification.rootCauseType().getSimpleName()
                        + "]");
                return true;
            }

            logger.error("Erro Temporário no Listener [categoria="
                    + classification.category()
                    + detailSuffix
                    + ", origem="
                    + classification.origin()
                    + ", causa="
                    + classification.rootCauseType().getSimpleName()
                    + "]");
            return false;
        }
    }
}
