/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import jakarta.mail.Address;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import mail.config.MailFailureClassification.FailureCategory;
import mail.config.MailFailureClassification.FailureOrigin;
import mail.config.MailFailureClassification.SmtpFailureDetail;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException;
import org.eclipse.angus.mail.util.MailConnectException;
import org.eclipse.angus.mail.util.SocketConnectException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.support.ListenerExecutionFailedException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.MailSendException;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.messaging.handler.annotation.support.MethodArgumentNotValidException;
import org.springframework.messaging.handler.annotation.support.MethodArgumentTypeMismatchException;
import org.springframework.messaging.handler.invocation.MethodArgumentResolutionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

public class MailFailureClassifier {

    private static final int MAX_DEPTH = 64;

    public MailFailureClassification classify(Throwable throwable) {
        if (throwable == null) {
            return new MailFailureClassification(
                    FailureCategory.TRANSIENT, FailureOrigin.UNKNOWN, true, Throwable.class);
        }

        AmqpRejectAndDontRequeueException aradre = findInCauseChain(throwable, AmqpRejectAndDontRequeueException.class);
        if (aradre != null) {
            if (aradre.getCause() == null || isThrownByEmailConsumer(aradre)) {
                return new MailFailureClassification(
                        FailureCategory.CONTRACT,
                        FailureOrigin.CONTRACT_VALIDATION,
                        false,
                        AmqpRejectAndDontRequeueException.class);
            }
            MailFailureClassification inner = classifyInternal(aradre.getCause());
            return new MailFailureClassification(
                    inner.category(), inner.origin(), false, inner.rootCauseType(), inner.smtpDetail());
        }

        return classifyInternal(throwable);
    }

    private MailFailureClassification classifyInternal(Throwable throwable) {
        Throwable unwrapped = unwrapContainerAndAdapterWrappers(throwable);

        Throwable conversionFailure = findConversionOrResolutionFailure(unwrapped);
        if (conversionFailure != null) {
            return new MailFailureClassification(
                    FailureCategory.CONTRACT,
                    FailureOrigin.CONVERSION_ADAPTER,
                    false,
                    conversionFailure.getClass());
        }

        Throwable mailRoot = findMailRoot(unwrapped);
        if (mailRoot != null) {
            return classifyMailFailure(mailRoot);
        }

        Throwable dbTransient = findDatabaseTransientFailure(unwrapped);
        if (dbTransient != null) {
            return new MailFailureClassification(
                    FailureCategory.DATABASE_TRANSIENT,
                    FailureOrigin.DATABASE,
                    true,
                    dbTransient.getClass());
        }

        MailFailureClassification programmingOrBoundary = classifyProgrammingOrBoundaryFailure(unwrapped);
        if (programmingOrBoundary != null) {
            return programmingOrBoundary;
        }

        return new MailFailureClassification(
                FailureCategory.TRANSIENT, FailureOrigin.UNKNOWN, true, unwrapped.getClass());
    }

    private static Throwable unwrapContainerAndAdapterWrappers(Throwable root) {
        Throwable current = root;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        int depth = 0;

        while (current != null && depth < MAX_DEPTH && visited.add(current)) {
            Throwable next = null;
            if (current instanceof ListenerExecutionFailedException) {
                next = current.getCause();
            } else if (current instanceof UndeclaredThrowableException ute) {
                next = ute.getUndeclaredThrowable() != null ? ute.getUndeclaredThrowable() : ute.getCause();
            } else if (current instanceof InvocationTargetException ite) {
                next = ite.getTargetException() != null ? ite.getTargetException() : ite.getCause();
            } else if (current instanceof MessagingException && !isMessagingTerminalException(current)) {
                next = current.getCause();
            }

            if (next == null) {
                break;
            }
            current = next;
            depth++;
        }
        return current;
    }

    private static boolean isMessagingTerminalException(Throwable throwable) {
        return throwable instanceof MessageConversionException
                || throwable instanceof MethodArgumentNotValidException
                || throwable instanceof MethodArgumentTypeMismatchException
                || throwable instanceof MethodArgumentResolutionException;
    }

    private static Throwable findConversionOrResolutionFailure(Throwable root) {
        Throwable current = root;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        int depth = 0;

        while (current != null && depth < MAX_DEPTH && visited.add(current)) {
            if (current instanceof org.springframework.amqp.support.converter.MessageConversionException
                    || current instanceof MessageConversionException
                    || current instanceof MethodArgumentNotValidException
                    || current instanceof MethodArgumentTypeMismatchException
                    || current instanceof MethodArgumentResolutionException
                    || current instanceof JsonProcessingException) {
                return current;
            }
            current = current.getCause();
            depth++;
        }
        return null;
    }

    private static Throwable findMailRoot(Throwable root) {
        Throwable current = root;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        int depth = 0;

        while (current != null && depth < MAX_DEPTH && visited.add(current)) {
            if (current instanceof MailException || current instanceof jakarta.mail.MessagingException) {
                return current;
            }
            current = current.getCause();
            depth++;
        }
        return null;
    }

    private static MailFailureClassification classifyMailFailure(Throwable mailRoot) {
        List<Throwable> nodes = collectMailFailureNodes(mailRoot);

        for (Throwable current : nodes) {
            Integer rc = extractSmtpReturnCode(current);
            if (rc != null && isPermanentSmtpCode(rc)) {
                return new MailFailureClassification(
                        FailureCategory.SMTP_PERMANENT,
                        FailureOrigin.SMTP_TRANSPORT,
                        false,
                        current.getClass(),
                        SmtpFailureDetail.EXPLICIT_REJECTION_PERMANENT);
            }
        }

        for (Throwable current : nodes) {
            Integer rc = extractSmtpReturnCode(current);
            if (rc != null && isTransientSmtpCode(rc)) {
                return new MailFailureClassification(
                        FailureCategory.SMTP_TRANSIENT,
                        FailureOrigin.SMTP_TRANSPORT,
                        true,
                        current.getClass(),
                        SmtpFailureDetail.EXPLICIT_REJECTION_TRANSIENT);
            }
        }

        for (Throwable current : nodes) {
            if (current instanceof MailParseException
                    || current instanceof MailPreparationException
                    || current instanceof AddressException) {
                return new MailFailureClassification(
                        FailureCategory.SMTP_PERMANENT,
                        FailureOrigin.SMTP_TRANSPORT,
                        false,
                        current.getClass(),
                        SmtpFailureDetail.EXPLICIT_REJECTION_PERMANENT);
            }
        }

        for (Throwable current : nodes) {
            if (current instanceof SendFailedException sfe) {
                Address[] invalid = sfe.getInvalidAddresses();
                Address[] validUnsent = sfe.getValidUnsentAddresses();
                if (invalid != null && invalid.length > 0 && (validUnsent == null || validUnsent.length == 0)) {
                    return new MailFailureClassification(
                            FailureCategory.SMTP_PERMANENT,
                            FailureOrigin.SMTP_TRANSPORT,
                            false,
                            sfe.getClass(),
                            SmtpFailureDetail.EXPLICIT_REJECTION_PERMANENT);
                }
            }
        }

        for (Throwable current : nodes) {
            if (current instanceof MailAuthenticationException || current instanceof AuthenticationFailedException) {
                return new MailFailureClassification(
                        FailureCategory.SMTP_TRANSIENT,
                        FailureOrigin.SMTP_TRANSPORT,
                        true,
                        current.getClass(),
                        SmtpFailureDetail.AUTHENTICATION_OR_CONFIG_ERROR);
            }
        }

        for (Throwable current : nodes) {
            if (isPreTransmissionConnectionFailure(current)) {
                return new MailFailureClassification(
                        FailureCategory.SMTP_TRANSIENT,
                        FailureOrigin.SMTP_TRANSPORT,
                        true,
                        current.getClass(),
                        SmtpFailureDetail.CONNECTION_ERROR_BEFORE_TRANSMISSION);
            }
        }

        Throwable deepest = nodes.isEmpty() ? mailRoot : nodes.get(nodes.size() - 1);
        return new MailFailureClassification(
                FailureCategory.SMTP_TRANSIENT,
                FailureOrigin.SMTP_TRANSPORT,
                true,
                deepest.getClass(),
                SmtpFailureDetail.AMBIGUOUS_COMMUNICATION_FAILURE);
    }

    private static List<Throwable> collectMailFailureNodes(Throwable mailRoot) {
        Deque<Throwable> queue = new ArrayDeque<>();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Throwable> nodes = new ArrayList<>();
        queue.add(mailRoot);
        int steps = 0;

        while (!queue.isEmpty() && steps < MAX_DEPTH) {
            Throwable current = queue.poll();
            if (current == null || !visited.add(current)) {
                continue;
            }
            steps++;
            nodes.add(current);

            if (current instanceof MailSendException mse) {
                for (Exception nested : mse.getMessageExceptions()) {
                    if (nested != null && !visited.contains(nested)) {
                        queue.add(nested);
                    }
                }
            }
            if (current instanceof jakarta.mail.MessagingException me) {
                Exception nextEx = me.getNextException();
                if (nextEx != null && !visited.contains(nextEx)) {
                    queue.add(nextEx);
                }
            }
            if (current.getCause() != null && !visited.contains(current.getCause())) {
                queue.add(current.getCause());
            }
        }
        return nodes;
    }

    private static Integer extractSmtpReturnCode(Throwable ex) {
        if (ex instanceof SMTPSendFailedException smtpSend) {
            return smtpSend.getReturnCode();
        }
        if (ex instanceof SMTPAddressFailedException smtpAddr) {
            return smtpAddr.getReturnCode();
        }
        if (ex instanceof SMTPSenderFailedException smtpSender) {
            return smtpSender.getReturnCode();
        }
        return null;
    }

    private static boolean isPreTransmissionConnectionFailure(Throwable ex) {
        return ex instanceof MailConnectException
                || ex instanceof SocketConnectException
                || ex instanceof ConnectException
                || ex instanceof UnknownHostException
                || ex instanceof NoRouteToHostException;
    }

    private static boolean isPermanentSmtpCode(int returnCode) {
        return returnCode >= 500 && returnCode < 600;
    }

    private static boolean isTransientSmtpCode(int returnCode) {
        return returnCode >= 400 && returnCode < 500;
    }

    private static Throwable findDatabaseTransientFailure(Throwable root) {
        Throwable current = root;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        int depth = 0;

        while (current != null && depth < MAX_DEPTH && visited.add(current)) {
            if (current instanceof DataAccessResourceFailureException
                    || current instanceof TransientDataAccessException
                    || current instanceof RecoverableDataAccessException
                    || current instanceof CannotCreateTransactionException
                    || current instanceof TransactionSystemException
                    || current instanceof CannotGetJdbcConnectionException
                    || current instanceof SQLTransientException
                    || current instanceof SQLRecoverableException
                    || current instanceof SQLTimeoutException) {
                return current;
            }
            if (current instanceof SQLException sqlEx && isTransientSqlState(sqlEx.getSQLState())) {
                return current;
            }
            current = current.getCause();
            depth++;
        }
        return null;
    }

    private static boolean isTransientSqlState(String sqlState) {
        return sqlState != null
                && (sqlState.startsWith("08")
                        || sqlState.startsWith("40")
                        || sqlState.startsWith("53")
                        || sqlState.startsWith("57"));
    }

    private static MailFailureClassification classifyProgrammingOrBoundaryFailure(Throwable root) {
        Throwable current = root;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        int depth = 0;

        while (current != null && depth < MAX_DEPTH && visited.add(current)) {
            if (current instanceof NullPointerException) {
                return new MailFailureClassification(
                        FailureCategory.INTERNAL,
                        detectOrigin(current),
                        false,
                        NullPointerException.class);
            }
            if (current instanceof IllegalArgumentException
                    || current instanceof ClassCastException
                    || current instanceof NoSuchMethodException) {
                FailureOrigin origin = detectOrigin(current);
                FailureCategory category = origin == FailureOrigin.CONVERSION_ADAPTER
                        ? FailureCategory.CONTRACT
                        : FailureCategory.INTERNAL;
                return new MailFailureClassification(category, origin, false, current.getClass());
            }
            current = current.getCause();
            depth++;
        }
        return null;
    }

    private static FailureOrigin detectOrigin(Throwable ex) {
        StackTraceElement[] stack = ex.getStackTrace();
        if (stack != null && stack.length > 0) {
            String topClass = stack[0].getClassName();
            if (topClass.startsWith("com.fasterxml.jackson.")
                    || topClass.startsWith("org.springframework.amqp.support.converter.")
                    || topClass.startsWith("org.springframework.messaging.")) {
                return FailureOrigin.CONVERSION_ADAPTER;
            }
        }
        return FailureOrigin.APPLICATION_CODE;
    }

    private static boolean isThrownByEmailConsumer(Throwable ex) {
        StackTraceElement[] stack = ex.getStackTrace();
        if (stack == null) {
            return false;
        }
        for (StackTraceElement frame : stack) {
            if (frame.getClassName().startsWith("mail.service.EmailConsumer")) {
                return true;
            }
        }
        return false;
    }

    private static <T extends Throwable> T findInCauseChain(Throwable root, Class<T> targetType) {
        Throwable current = root;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        int depth = 0;

        while (current != null && depth < MAX_DEPTH && visited.add(current)) {
            if (targetType.isInstance(current)) {
                return targetType.cast(current);
            }
            current = current.getCause();
            depth++;
        }
        return null;
    }
}
