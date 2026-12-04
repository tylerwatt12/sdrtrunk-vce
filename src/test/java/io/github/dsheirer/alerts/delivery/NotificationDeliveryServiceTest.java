package io.github.dsheirer.alerts.delivery;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.dsheirer.alerts.AlertEvent;
import io.github.dsheirer.alerts.AlertRule;
import io.github.dsheirer.alerts.AlertTopic;
import io.github.dsheirer.alerts.NotificationDestination;
import io.github.dsheirer.alerts.TopicAlertConfiguration;
import io.github.dsheirer.alerts.TopicAlertService;
import io.github.dsheirer.database.SdrTrunkDatabaseStartup;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NotificationDeliveryServiceTest
{
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;

    @Test void savedSecretsAreOmittedPreservedAndExplicitlyClearedWithRevisionChecks() throws Exception
    {
        Path database = database();
        var settings = new NotificationConnectorSettings(database);
        settings.update(JSON.readTree("{\"connectors_revision\":1,\"smtp\":{\"password\":\"private smtp secret\"},\"pushover\":{\"application_token\":\"" + "a".repeat(30) + "\"}}"));
        assertFalse(JSON.writeValueAsString(settings.publicView()).contains("private smtp secret"));
        assertFalse(JSON.writeValueAsString(settings.publicView()).contains("a".repeat(30)));
        settings.update(JSON.readTree("{\"connectors_revision\":2,\"smtp\":{\"host\":\"mail.example.test\"}}"));
        assertEquals("private smtp secret", settings.get().smtp().password());
        assertThrows(java.util.ConcurrentModificationException.class, () -> settings.update(JSON.readTree("{\"connectors_revision\":2}")));
        settings.update(JSON.readTree("{\"connectors_revision\":3,\"smtp\":{\"password\":\"\"},\"pushover\":{\"application_token\":\"\"}}"));
        var reopened = new NotificationConnectorSettings(database);
        assertEquals("", reopened.get().smtp().password()); assertEquals("", reopened.get().pushover().applicationToken());
    }

    @Test void browserRenewalKeepsIdentityAndCannotReviveExpiredUnchangedMaterialOrUseOldToken() throws Exception
    {
        Path database = database();
        try(var alerts = new TopicAlertService(database); var delivery = new NotificationDeliveryService(database, alerts, List.of()))
        {
            configure(alerts);
            delivery.updateSettings(JSON.readTree("{\"connectors_revision\":1,\"browser\":{\"enabled\":true}}"));
            var subscription = JSON.valueToTree(Map.of("endpoint", "https://fcm.googleapis.com/fcm/send/test", "keys", Map.of(
                "p256dh", WebPushCodec.generateKeys().publicKey(), "auth", Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16]))));
            var enrollment = delivery.enroll(List.of("team"), subscription);
            String token = (String)enrollment.get("manage_token"); var original = delivery.managedDestination(token);
            var browser = (NotificationDestination.Browser)original.target();
            alerts.markBrowserSubscriptionExpired(original.id(), browser.endpoint(), browser.p256dh(), browser.auth());
            delivery.refreshSubscription(token, subscription);
            assertTrue(((NotificationDestination.Browser)delivery.managedDestination(token).target()).subscriptionExpired());
            var enrolledAgain = delivery.enroll(List.of("team"), subscription);
            assertEquals(original.id(), enrolledAgain.get("device_id"));
            assertEquals("reconnect_required", enrolledAgain.get("status"));
            assertThrows(SecurityException.class, () -> delivery.managedDestination(token));
            String currentToken = (String)enrolledAgain.get("manage_token");
            ((com.fasterxml.jackson.databind.node.ObjectNode)subscription).put("endpoint", "https://fcm.googleapis.com/fcm/send/renewed");
            delivery.refreshSubscription(currentToken, subscription);
            assertFalse(((NotificationDestination.Browser)delivery.managedDestination(currentToken).target()).subscriptionExpired());
            delivery.disconnect(currentToken); assertThrows(SecurityException.class, () -> delivery.managedDestination(currentToken));
        }
    }

    @Test void slowSmtpDoesNotBlockPushoverAndExplicitRetryingTestDoesNotClaimAutomaticRetry() throws Exception
    {
        Path database = database();
        CountDownLatch smtpStarted = new CountDownLatch(1), release = new CountDownLatch(1), pushed = new CountDownLatch(1);
        NotificationConnector smtp = new NotificationConnector()
        {
            public String id() { return "smtp"; }
            public Result send(Message message, NotificationDestination destination) throws Exception
            {
                smtpStarted.countDown(); release.await(3, TimeUnit.SECONDS); return Result.retry("Will retry");
            }
        };
        NotificationConnector pushover = new NotificationConnector()
        {
            public String id() { return "pushover"; }
            public Result send(Message message, NotificationDestination destination) { pushed.countDown(); return Result.accepted(); }
        };
        try(var alerts = new TopicAlertService(database); var delivery = new NotificationDeliveryService(database, alerts, List.of(smtp, pushover)))
        {
            configure(alerts);
            delivery.updateSettings(JSON.readTree("{\"connectors_revision\":1,\"smtp\":{\"enabled\":true,\"host\":\"localhost\",\"from_address\":\"sender@example.test\"},\"pushover\":{\"enabled\":true,\"application_token\":\"" + "a".repeat(30) + "\"}}"));
            alerts.saveDestination(new NotificationDestination("email", "Duty email", true, new NotificationDestination.Email("team@example.test"), List.of("team")));
            alerts.saveDestination(new NotificationDestination("push", "Duty phones", true, new NotificationDestination.Pushover("u".repeat(30)), List.of("team")));
            alerts.start(); delivery.start();
            alerts.observe(new AlertEvent("call", System.currentTimeMillis(), "call", Map.of()));
            assertTrue(smtpStarted.await(4, TimeUnit.SECONDS));
            assertTrue(pushed.await(1, TimeUnit.SECONDS), "Pushover has its own worker while SMTP is blocked");
            release.countDown();
            var test = delivery.testDestination("email");
            assertEquals("retry", test.get("status"));
            assertTrue(((String)test.get("message")).contains("will not retry automatically"));
        }
        finally { release.countDown(); }
    }

    @Test void closeWaitsForInterruptedDeliveryWorkerToFinishBeforeReturning() throws Exception
    {
        Path database = database();
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1),
            release = new CountDownLatch(1), exited = new CountDownLatch(1), connectorClosed = new CountDownLatch(1);
        NotificationConnector smtp = new NotificationConnector()
        {
            public String id() { return "smtp"; }
            public Result send(Message message, NotificationDestination destination) throws Exception
            {
                entered.countDown();
                try { new CountDownLatch(1).await(); }
                catch(InterruptedException expected)
                {
                    interrupted.countDown();
                    release.await(2, TimeUnit.SECONDS);
                }
                finally { exited.countDown(); }
                return Result.retry("Interrupted fixture delivery");
            }
            public void close() { connectorClosed.countDown(); }
        };
        try(var alerts = new TopicAlertService(database);
            var delivery = new NotificationDeliveryService(database, alerts, List.of(smtp));
            var closer = java.util.concurrent.Executors.newSingleThreadExecutor())
        {
            try
            {
                configure(alerts);
                delivery.updateSettings(JSON.readTree("{\"connectors_revision\":1,\"smtp\":{\"enabled\":true,\"host\":\"localhost\",\"from_address\":\"sender@example.test\"}}"));
                alerts.saveDestination(new NotificationDestination("email", "Duty email", true,
                    new NotificationDestination.Email("team@example.test"), List.of("team")));
                delivery.start(); alerts.observe(new AlertEvent("call", System.currentTimeMillis(), "call", Map.of()));
                assertTrue(entered.await(4, TimeUnit.SECONDS));
                var closing = closer.submit(delivery::close);
                assertTrue(interrupted.await(1, TimeUnit.SECONDS));
                assertTrue(connectorClosed.await(1, TimeUnit.SECONDS));
                assertThrows(java.util.concurrent.TimeoutException.class, () -> closing.get(100, TimeUnit.MILLISECONDS),
                    "close must wait for the interrupted worker, including its unwinding work");
                release.countDown(); closing.get(2, TimeUnit.SECONDS);
                assertEquals(0, exited.getCount(), "No delivery worker remains active after a completed close");
            }
            finally { release.countDown(); }
        }
    }

    private Path database() throws Exception
    {
        Path database = directory.resolve("notifications-" + System.nanoTime() + ".sqlite");
        SdrTrunkDatabaseStartup.createGlobalDatabase(database); return database;
    }
    private static void configure(TopicAlertService alerts) throws Exception
    {
        var config = alerts.configuration();
        alerts.updateConfiguration(new TopicAlertConfiguration(config.revision(), true, "Receiver", "https://vce.example.test",
            List.of(AlertTopic.administratorAlerts(), new AlertTopic("team", "Team", "", true, true, false)),
            List.of(new AlertRule("rule", "Team call", "team", true, "call", "", "", "", "", null, null, null, 60, "talkgroup", false, "Call", "Call activity", "details")), false), config.revision());
    }
}
