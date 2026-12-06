/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.config;

import org.springframework.retry.RetryContext;
import org.springframework.retry.RetryPolicy;
import org.springframework.retry.context.RetryContextSupport;
import org.springframework.util.Assert;

public class MailListenerRetryPolicy implements RetryPolicy {

    private final int maxAttempts;
    private final transient MailFailureClassifier classifier;

    public MailListenerRetryPolicy(int maxAttempts, MailFailureClassifier classifier) {
        Assert.isTrue(maxAttempts >= 1, "maxAttempts deve ser >= 1");
        Assert.notNull(classifier, "classifier nao pode ser nulo");
        this.maxAttempts = maxAttempts;
        this.classifier = classifier;
    }

    @Override
    public boolean canRetry(RetryContext context) {
        Throwable lastThrowable = context.getLastThrowable();
        if (lastThrowable == null) {
            return context.getRetryCount() < maxAttempts;
        }
        return classifier.classify(lastThrowable).retryable() && context.getRetryCount() < maxAttempts;
    }

    @Override
    public RetryContext open(RetryContext parent) {
        return new MailRetryContext(parent);
    }

    @Override
    public void close(RetryContext context) {
        // Sem recursos externos a liberar
    }

    @Override
    public void registerThrowable(RetryContext context, Throwable throwable) {
        ((MailRetryContext) context).registerThrowable(throwable);
        if (throwable != null && !classifier.classify(throwable).retryable()) {
            context.setAttribute(RetryContext.NO_RECOVERY, Boolean.TRUE);
        }
    }

    @Override
    public int getMaxAttempts() {
        return maxAttempts;
    }

    private static final class MailRetryContext extends RetryContextSupport {
        private MailRetryContext(RetryContext parent) {
            super(parent);
        }
    }
}
