/*
 * Copyright (c) 2026 Gabriel Tanaka (https://github.com/iXDGabrielTK)
 * SPDX-License-Identifier: AGPL-3.0-only
 * Consulte o arquivo LICENSE na raiz do projeto.
 */
package mail.service;

import jakarta.mail.Address;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class ControlledSmtpServer implements AutoCloseable {

    enum Behavior {
        ACCEPT,
        STALL_ON_GREETING,
        STALL_AFTER_DATA_BODY,
        REJECT_RCPT_PERMANENT,
        REJECT_RCPT_TRANSIENT
    }

    record CapturedEmail(
            String envelopeFrom,
            List<String> envelopeTo,
            List<String> fromHeaders,
            List<String> toHeaders,
            String subject,
            String decodedBody,
            String rawWireMessage
    ) {
    }

    private final ServerSocket serverSocket;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicInteger connectionAttempts = new AtomicInteger();
    private final Queue<Behavior> scriptedBehaviors = new ConcurrentLinkedQueue<>();
    private final AtomicReference<Behavior> defaultBehavior = new AtomicReference<>(Behavior.ACCEPT);
    private final List<CapturedEmail> capturedEmails = new CopyOnWriteArrayList<>();
    private final Set<Socket> activeSockets = Collections.synchronizedSet(new HashSet<>());
    private volatile CountDownLatch stallLatch = new CountDownLatch(1);
    private final Thread acceptThread;

    ControlledSmtpServer() throws IOException {
        this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        this.acceptThread = new Thread(this::acceptLoop, "controlled-smtp-accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    int getPort() {
        return serverSocket.getLocalPort();
    }

    int getConnectionAttempts() {
        return connectionAttempts.get();
    }

    List<CapturedEmail> getCapturedEmails() {
        return List.copyOf(capturedEmails);
    }

    void reset(Behavior nextDefaultBehavior) {
        scriptedBehaviors.clear();
        defaultBehavior.set(nextDefaultBehavior);
        capturedEmails.clear();
        connectionAttempts.set(0);
        releaseStallsAndResetLatch();
        closeActiveSockets();
    }

    void setDefaultBehavior(Behavior behavior) {
        defaultBehavior.set(behavior);
    }

    void enqueueBehaviors(Behavior... behaviors) {
        scriptedBehaviors.addAll(Arrays.asList(behaviors));
    }

    private void releaseStallsAndResetLatch() {
        CountDownLatch current = this.stallLatch;
        this.stallLatch = new CountDownLatch(1);
        current.countDown();
    }

    private void acceptLoop() {
        while (running.get() && !serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                activeSockets.add(socket);
                Thread worker = new Thread(() -> handleConnection(socket), "controlled-smtp-conn");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException ignored) {
                if (!running.get()) {
                    break;
                }
            }
        }
    }

    private void handleConnection(Socket socket) {
        Behavior behavior = scriptedBehaviors.poll();
        if (behavior == null) {
            behavior = defaultBehavior.get();
        }
        connectionAttempts.incrementAndGet();
        CountDownLatch currentStallLatch = this.stallLatch;

        try (socket;
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                BufferedWriter writer = new BufferedWriter(
                        new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.ISO_8859_1))) {

            if (behavior == Behavior.STALL_ON_GREETING) {
                awaitStall(currentStallLatch);
                return;
            }

            writeLine(writer, "220 localhost ESMTP ControlledSmtpServer");

            String envelopeFrom = null;
            List<String> envelopeTo = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null) {
                String upper = line.toUpperCase(Locale.ROOT);
                if (upper.startsWith("EHLO")) {
                    writeLine(writer, "250-localhost");
                    writeLine(writer, "250-AUTH PLAIN LOGIN");
                    writeLine(writer, "250 OK");
                } else if (upper.startsWith("HELO")) {
                    writeLine(writer, "250 localhost");
                } else if (upper.startsWith("AUTH PLAIN")) {
                    if (line.trim().equalsIgnoreCase("AUTH PLAIN")) {
                        writeLine(writer, "334 ");
                        reader.readLine();
                    }
                    writeLine(writer, "235 2.7.0 Authentication successful");
                } else if (upper.startsWith("AUTH LOGIN")) {
                    writeLine(writer, "334 VXNlcm5hbWU6");
                    reader.readLine();
                    writeLine(writer, "334 UGFzc3dvcmQ6");
                    reader.readLine();
                    writeLine(writer, "235 2.7.0 Authentication successful");
                } else if (upper.startsWith("MAIL FROM:")) {
                    envelopeFrom = extractAngleAddress(line.substring("MAIL FROM:".length()));
                    envelopeTo.clear();
                    writeLine(writer, "250 2.1.0 OK");
                } else if (upper.startsWith("RCPT TO:")) {
                    if (behavior == Behavior.REJECT_RCPT_PERMANENT) {
                        writeLine(writer, "550 5.1.1 User unknown");
                    } else if (behavior == Behavior.REJECT_RCPT_TRANSIENT) {
                        writeLine(writer, "451 4.3.0 Try again later");
                    } else {
                        envelopeTo.add(extractAngleAddress(line.substring("RCPT TO:".length())));
                        writeLine(writer, "250 2.1.5 OK");
                    }
                } else if (upper.equals("DATA")) {
                    writeLine(writer, "354 End data with <CR><LF>.<CR><LF>");
                    StringBuilder rawBuilder = new StringBuilder();
                    String dataLine;
                    while ((dataLine = reader.readLine()) != null) {
                        if (".".equals(dataLine)) {
                            break;
                        }
                        if (dataLine.startsWith("..")) {
                            dataLine = dataLine.substring(1);
                        }
                        rawBuilder.append(dataLine).append("\r\n");
                    }
                    String rawWire = rawBuilder.toString();
                    capturedEmails.add(parseCapturedEmail(envelopeFrom, envelopeTo, rawWire));
                    if (behavior == Behavior.STALL_AFTER_DATA_BODY) {
                        awaitStall(currentStallLatch);
                        return;
                    }
                    writeLine(writer, "250 2.0.0 OK queued");
                } else if (upper.equals("RSET")) {
                    envelopeFrom = null;
                    envelopeTo.clear();
                    writeLine(writer, "250 2.0.0 Reset OK");
                } else if (upper.equals("NOOP")) {
                    writeLine(writer, "250 2.0.0 OK");
                } else if (upper.equals("QUIT")) {
                    writeLine(writer, "221 2.0.0 Bye");
                    break;
                } else {
                    writeLine(writer, "502 5.5.1 Command not implemented");
                }
            }
        } catch (IOException ignored) {
            // Cliente encerrou a conexão (ex: timeout de leitura)
        } finally {
            activeSockets.remove(socket);
        }
    }

    private static void awaitStall(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void writeLine(BufferedWriter writer, String line) throws IOException {
        writer.write(line);
        writer.write("\r\n");
        writer.flush();
    }

    private static String extractAngleAddress(String rawArg) {
        String trimmed = rawArg.trim();
        int open = trimmed.indexOf('<');
        int close = trimmed.indexOf('>');
        if (open >= 0 && close > open) {
            return trimmed.substring(open + 1, close).trim();
        }
        return trimmed;
    }

    private static CapturedEmail parseCapturedEmail(
            String envelopeFrom, List<String> envelopeTo, String rawWire) {
        try {
            Session emptySession = Session.getInstance(new Properties());
            MimeMessage mime = new MimeMessage(
                    emptySession,
                    new ByteArrayInputStream(rawWire.getBytes(StandardCharsets.ISO_8859_1)));
            List<String> froms = extractAddresses(mime.getFrom());
            List<String> tos = extractAddresses(mime.getAllRecipients());
            String subject = mime.getSubject();
            Object content = mime.getContent();
            String decodedBody = content != null ? content.toString() : "";
            return new CapturedEmail(
                    envelopeFrom,
                    List.copyOf(envelopeTo),
                    froms,
                    tos,
                    subject,
                    decodedBody,
                    rawWire);
        } catch (Exception ex) {
            return new CapturedEmail(
                    envelopeFrom,
                    List.copyOf(envelopeTo),
                    List.of(),
                    List.of(),
                    "",
                    rawWire,
                    rawWire);
        }
    }

    private static List<String> extractAddresses(Address[] addresses) {
        if (addresses == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>(addresses.length);
        for (Address address : addresses) {
            result.add(address.toString());
        }
        return List.copyOf(result);
    }

    private void closeActiveSockets() {
        List<Socket> snapshot;
        synchronized (activeSockets) {
            snapshot = new ArrayList<>(activeSockets);
        }
        for (Socket socket : snapshot) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Melhor esforço para fechar sockets abertos no encerramento
            }
        }
    }

    @Override
    public void close() throws IOException {
        running.set(false);
        releaseStallsAndResetLatch();
        closeActiveSockets();
        serverSocket.close();
    }
}
