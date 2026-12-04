package io.github.dsheirer.alerts.delivery;

import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import io.github.dsheirer.alerts.NotificationDestination;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class NotificationConnectorTest
{
    private static final NotificationConnector.Message MESSAGE = new NotificationConnector.Message("test-id", "TEST: Radio", "Call activity",
        "https://vce.example.test/?view=topics", System.currentTimeMillis(), System.currentTimeMillis() + 60_000);

    @Test void pushoverUsesSavedKeysBoundsUnicodeAndDistinguishesAcceptanceQuotaAndRejection() throws Exception
    {
        AtomicInteger status = new AtomicInteger(200);
        AtomicReference<String> response = new AtomicReference<>("{\"status\":1}");
        AtomicReference<Map<String,String>> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/messages", exchange -> {
            Map<String,String> values = new LinkedHashMap<>();
            for(String pair: new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&"))
            {
                String[] field = pair.split("=", 2); values.put(field[0], URLDecoder.decode(field[1], StandardCharsets.UTF_8));
            }
            received.set(values);
            byte[] body = response.get().getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(status.get(), body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        var destination = new NotificationDestination("person", "Responder", true, new NotificationDestination.Pushover("u".repeat(30)), List.of());
        try(var connector = new PushoverNotificationConnector(() -> new NotificationConnectorSettings.Pushover(true, "a".repeat(30)),
            URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/messages"), HttpClient.newHttpClient()))
        {
            var message = new NotificationConnector.Message(MESSAGE.id(), MESSAGE.title(), "🎧".repeat(1100), MESSAGE.url(), MESSAGE.createdAtMs(), MESSAGE.expiresAtMs());
            assertEquals("accepted", connector.send(message, destination).status());
            assertEquals("a".repeat(30), received.get().get("token"));
            assertEquals("u".repeat(30), received.get().get("user"));
            String body = received.get().get("message"); assertEquals(1024, body.codePointCount(0, body.length()));
            assertTrue(body.endsWith("…")); assertFalse(received.get().containsKey("priority"));
            assertTrue(Long.parseLong(received.get().get("ttl")) > 0);
            response.set("{\"status\":0,\"errors\":[\"secret provider response\"]}");
            var rejected = connector.send(MESSAGE, destination);
            assertEquals("failed", rejected.status()); assertFalse(rejected.message().contains("secret"));
            status.set(429); assertTrue(connector.send(MESSAGE, destination).message().contains("quota"));
            status.set(503); assertEquals("retry", connector.send(MESSAGE, destination).status());
        }
        finally { server.stop(0); }
    }

    @Test void smtpSendsOneUtf8EmailAndDoesNotTreatFailedQuitAsFailedAcceptance() throws Exception
    {
        try(var server = new FakeSmtp(250, true); var connector = new SmtpNotificationConnector(server::settings))
        {
            var destination = new NotificationDestination("email", "Duty team", true, new NotificationDestination.Email("team@example.test"), List.of());
            assertEquals("accepted", connector.send(MESSAGE, destination).status());
            String transcript = server.transcript.get();
            assertTrue(transcript.contains("MAIL FROM:<sender@example.test>"));
            assertTrue(transcript.contains("RCPT TO:<team@example.test>"));
            assertTrue(transcript.contains("Message-ID: <test-id@vce.notification>"));
            assertTrue(transcript.contains("charset=UTF-8"));
            assertTrue(transcript.contains("Call activity"));
            assertTrue(transcript.contains(MESSAGE.url()));
        }
    }

    @Test void smtpClassifiesTemporaryAndPermanentRecipientFailures() throws Exception
    {
        var destination = new NotificationDestination("email", "Duty team", true, new NotificationDestination.Email("team@example.test"), List.of());
        try(var server = new FakeSmtp(450, false); var connector = new SmtpNotificationConnector(server::settings))
        {
            assertEquals("retry", connector.send(MESSAGE, destination).status());
        }
        try(var server = new FakeSmtp(550, false); var connector = new SmtpNotificationConnector(server::settings))
        {
            var result = connector.send(MESSAGE, destination);
            assertEquals("failed", result.status()); assertFalse(result.message().contains("private SMTP detail"));
        }
    }

    private static final class FakeSmtp implements AutoCloseable
    {
        final ServerSocket socket;
        final java.util.concurrent.ExecutorService executor = Executors.newSingleThreadExecutor();
        final Future<?> task;
        final AtomicReference<String> transcript = new AtomicReference<>("");
        FakeSmtp(int recipientCode, boolean failQuit) throws Exception
        {
            socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()); socket.setSoTimeout(5000);
            task = executor.submit(() -> {
                try(Socket connection = socket.accept())
                {
                    connection.setSoTimeout(5000);
                    BufferedReader input = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
                    PrintWriter output = new PrintWriter(connection.getOutputStream(), true, StandardCharsets.UTF_8);
                    output.print("220 test SMTP\r\n"); output.flush();
                    StringBuilder seen = new StringBuilder(); boolean data = false;
                    for(String line; (line = input.readLine()) != null; )
                    {
                        seen.append(line).append('\n'); transcript.set(seen.toString());
                        if(data)
                        {
                            if(line.equals(".")) { data = false; output.print("250 accepted\r\n"); output.flush(); }
                            continue;
                        }
                        if(line.startsWith("EHLO")) output.print("250-localhost\r\n250 8BITMIME\r\n");
                        else if(line.startsWith("MAIL FROM")) output.print("250 sender ok\r\n");
                        else if(line.startsWith("RCPT TO")) output.print(recipientCode + " private SMTP detail\r\n");
                        else if(line.equals("DATA")) { data = true; output.print("354 send data\r\n"); }
                        else if(line.equals("QUIT")) { if(!failQuit) { output.print("221 bye\r\n"); output.flush(); } break; }
                        else output.print("250 ok\r\n");
                        output.flush();
                    }
                }
                catch(Exception e) { throw new RuntimeException(e); }
            });
        }
        NotificationConnectorSettings.Smtp settings()
        {
            return new NotificationConnectorSettings.Smtp(true, "127.0.0.1", socket.getLocalPort(), "none", "", "", "sender@example.test", "Radio");
        }
        @Override public void close() throws Exception { socket.close(); executor.shutdownNow(); executor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS); }
    }
}
