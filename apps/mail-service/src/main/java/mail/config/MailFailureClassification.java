/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.config;

public record MailFailureClassification(
        FailureCategory category,
        FailureOrigin origin,
        boolean retryable,
        Class<? extends Throwable> rootCauseType,
        SmtpFailureDetail smtpDetail
) {

    public MailFailureClassification(
            FailureCategory category,
            FailureOrigin origin,
            boolean retryable,
            Class<? extends Throwable> rootCauseType) {
        this(category, origin, retryable, rootCauseType, SmtpFailureDetail.NONE);
    }

    public boolean isTerminal() {
        return !retryable;
    }

    public enum FailureCategory {
        CONTRACT,
        SMTP_PERMANENT,
        SMTP_TRANSIENT,
        DATABASE_TRANSIENT,
        INTERNAL,
        TRANSIENT
    }

    public enum FailureOrigin {
        CONTRACT_VALIDATION,
        CONVERSION_ADAPTER,
        SMTP_TRANSPORT,
        DATABASE,
        APPLICATION_CODE,
        UNKNOWN
    }

    public enum SmtpFailureDetail {
        NONE,
        EXPLICIT_REJECTION_PERMANENT,
        EXPLICIT_REJECTION_TRANSIENT,
        AUTHENTICATION_OR_CONFIG_ERROR,
        CONNECTION_ERROR_BEFORE_TRANSMISSION,
        AMBIGUOUS_COMMUNICATION_FAILURE
    }
}
