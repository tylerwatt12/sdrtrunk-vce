/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.alerts;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.database.SdrTrunkDatabase;
import io.github.dsheirer.database.SdrTrunkDatabaseStartup;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TopicAlertStoreTest
{
    @TempDir Path mDirectory;
    private static final long NOW = 1_797_000_000_000L;

    @Test void heldConfigurationWriterDoesNotBlockCommittedAlertReads() throws Exception
    {
        Path path = mDirectory.resolve("read-isolation.sqlite"); TopicAlertStore store = store(path);
        var phone = browser("phone", "a"); store.saveDestination(phone);
        assertTrue(store.publish(topic(), "rule", "Rule", new AlertEvent("call", NOW, "call", Map.of()),
            "Title", "Body", "details", List.of(phone), NOW));
        String alertId = store.pendingDeliveries(1, NOW).getFirst().alertId();
        AtomicReference<Throwable> failure = new AtomicReference<>(); Thread writer = null;
        try(Connection held = SdrTrunkDatabase.open(path); Statement sql = held.createStatement())
        {
            sql.execute("BEGIN IMMEDIATE");
            writer = Thread.ofPlatform().start(() -> {
                try { expire(store, phone); } catch(Throwable exception) { failure.set(exception); }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while(java.util.Arrays.stream(writer.getStackTrace()).noneMatch(frame ->
                frame.getClassName().equals("org.sqlite.core.NativeDB") && frame.getMethodName().contains("step")))
            {
                if(System.nanoTime() >= deadline) throw new AssertionError("The fixture mutation did not reach SQLite");
                Thread.sleep(5);
            }
            CompletableFuture<Void> reads = CompletableFuture.runAsync(() -> {
                try
                {
                    for(int index = 0; index < 20; index++)
                    {
                        assertEquals(1, store.destinations().size());
                        assertFalse(target(store.destination(phone.id()).orElseThrow()).subscriptionExpired());
                        assertEquals(phone.id(), store.findBrowserByTokenHash(target(phone).manageTokenHash()).orElseThrow().id());
                        assertEquals(1, store.history(null, 10, 0).get("total"));
                        assertTrue(store.historyItem(alertId).isPresent());
                        assertEquals("Fire", store.configuration().topics().stream().filter(t -> t.id().equals("fire")).findFirst().orElseThrow().name());
                    }
                }
                catch(Exception exception) { throw new RuntimeException(exception); }
            });
            try { reads.get(2, TimeUnit.SECONDS); } finally { sql.execute("ROLLBACK"); }
        }
        finally { if(writer != null) writer.join(2000); }
        assertNull(failure.get()); assertTrue(target(store.destination(phone.id()).orElseThrow()).subscriptionExpired());
    }

    @Test void exactSourcePersistsWithAlertButNeverEntersPublicHistoryOrDelivery() throws Exception
    {
        Path path = mDirectory.resolve("source.sqlite"); TopicAlertStore store = store(path);
        var email = email("email"); store.saveDestination(email);
        String source = "00000000-0000-4000-8000-000000000001";
        var event = new AlertEvent("call", NOW, "call", Map.of(), AlertAction.Context.EMPTY, source);
        assertTrue(store.publish(topic(), "rule", "Rule", event, "Title", "Body", "details", List.of(email), NOW));
        var delivery = store.pendingDeliveries(1, NOW).getFirst(); TopicAlertStore restored = new TopicAlertStore(path);
        assertEquals(source, restored.sourceCallUuid(delivery.alertId()).orElseThrow());
        assertEquals(List.of(delivery.alertId()), restored.historyBySourceCallReferences(List.of(source, source)).stream().map(item -> item.get("id")).toList());
        assertTrue(restored.historyBySourceCallReferences(List.of("00000000-0000-4000-8000-000000000002")).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> restored.historyBySourceCallReferences(java.util.Collections.nCopies(129, source)));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for(Object publicValue: List.of(restored.history(null, 100, 0), restored.historyItem(delivery.alertId()).orElseThrow(), delivery, event))
        {
            String json = mapper.writeValueAsString(publicValue);
            assertFalse(json.contains(source)); assertFalse(json.contains("source_call_uuid")); assertFalse(json.contains("sourceCallUuid"));
        }
        var config = restored.configuration();
        restored.updateConfiguration(new TopicAlertConfiguration(config.revision(), config.enabled(), config.senderLabel(), config.browserSiteUrl(),
            List.of(AlertTopic.administratorAlerts(), new AlertTopic("fire", "Fire", "", false, true, false)), List.of(), false), config.revision());
        assertTrue(restored.sourceCallUuid(delivery.alertId()).isEmpty(), "Hidden topics cannot resolve source content");
        assertTrue(restored.historyBySourceCallReferences(List.of(source)).isEmpty());
    }

    @Test void destinationChangesCancelPendingDeliveriesAndRetriesRemainIndependent() throws Exception
    {
        Path path = mDirectory.resolve("alerts.sqlite"); TopicAlertStore store = store(path);
        var first = email("one"); var second = email("two"); store.saveDestination(first); store.saveDestination(second);
        assertTrue(store.publish(topic(), "rule", "Rule", new AlertEvent("event", NOW, "call", Map.of()), "Title", "Body", "details", List.of(first, second), NOW));
        var batch = store.pendingDeliveries(100, NOW); var one = batch.stream().filter(d -> d.destinationId().equals("one")).findFirst().orElseThrow();
        var two = batch.stream().filter(d -> d.destinationId().equals("two")).findFirst().orElseThrow();
        store.completeDelivery(one.id(), "retry", "", "Temporary failure", NOW + 1000);
        store.saveDestination(second.withTopicIds(List.of()));
        assertEquals("cancelled", store.delivery(two.id()).orElseThrow().state());
        assertTrue(store.pendingDeliveries(100, NOW).isEmpty());
        assertEquals(one.id(), store.pendingDeliveries("smtp", 100, NOW + 1000).getFirst().id());
        assertTrue(store.pendingDeliveries("direct", 100, NOW + 1000).isEmpty());
        store.completeDelivery(one.id(), "accepted", "", "", 0);
        assertTrue(store.pendingDeliveries(100, NOW + 1000).isEmpty());
        store.completeDelivery(one.id(), "failed", "", "Late local failure", 0);
        assertEquals("accepted", store.delivery(one.id()).orElseThrow().state());
    }

    @Test void browserOwnershipAndUnavailableExistingTopicChoicesSurviveReopen() throws Exception
    {
        Path path = mDirectory.resolve("browser.sqlite"); TopicAlertStore store = store(path);
        var phone = browser("phone", "c"); store.saveDestination(phone);
        var config = store.configuration();
        store.updateConfiguration(new TopicAlertConfiguration(config.revision(), config.enabled(), config.senderLabel(), config.browserSiteUrl(),
            List.of(AlertTopic.administratorAlerts(), new AlertTopic("fire", "Fire", "", false, false, false)), List.of(), false), config.revision());
        store.saveDestination(phone);
        var restored = new TopicAlertStore(path);
        assertEquals(List.of("fire"), restored.findBrowserByTokenHash("c".repeat(64)).orElseThrow().topicIds());
        assertThrows(IllegalArgumentException.class, () -> restored.saveDestination(browser("new", "d")));
        store.deleteDestination(phone.id()); assertTrue(restored.findBrowserByTokenHash("c".repeat(64)).isEmpty());
    }

    @Test void acceptsTheWholeMaximumFanoutAndRejectsCapacityWithoutPartialMessages() throws Exception
    {
        Path path = mDirectory.resolve("fanout.sqlite"); TopicAlertStore store = store(path);
        try(Connection connection = SdrTrunkDatabase.open(path); Statement sql = connection.createStatement()) { insertDestinations(sql); }
        var all = store.destinations(); assertEquals(1000, all.size());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.saveDestination(email("overflow"))).getMessage().contains("1000"));
        var event = new AlertEvent("a", NOW, "call", Map.of());
        assertTrue(store.publish(topic(), "rule", "Rule", event, "Title", "Body", "details", all, NOW));
        String firstId = store.pendingDeliveries(1, NOW).getFirst().alertId();
        assertEquals(1000, store.deliveriesForAlert(firstId).size());
        assertTrue(store.publish(topic(), "rule", "Rule", event, "Title", "Body", "details", all, NOW + 1));
        assertFalse(store.publish(topic(), "rule", "Rule", event, "Title", "Body", "details", List.of(all.getFirst()), NOW + 2));
        assertEquals(2, store.history(null, 100, 0).get("total"));
        try(Connection connection = SdrTrunkDatabase.open(path); Statement sql = connection.createStatement(); var rows = sql.executeQuery("SELECT count(*) FROM topic_alert_delivery WHERE state='pending'"))
        { rows.next(); assertEquals(2000, rows.getInt(1)); }
    }

    @Test void actualProviderAcceptanceSupersedesLocalCancellationExpiryAndFailureButNeverAnOpen() throws Exception
    {
        Path path = mDirectory.resolve("outcomes.sqlite"); TopicAlertStore store = store(path); var email = email("email"); store.saveDestination(email);
        for(String local: List.of("cancelled", "expired", "failed"))
        {
            store.publish(topic(), "rule", "Rule", new AlertEvent(local, NOW, "call", Map.of()), "Title", "Body", "details", List.of(email), NOW);
            long id = store.pendingDeliveries(1, NOW).getFirst().id();
            store.completeDelivery(id, local, "", "Local outcome", 0); store.completeDelivery(id, "accepted", "", "", 0);
            assertEquals("accepted", store.delivery(id).orElseThrow().state());
            store.completeDelivery(id, "opened", "", "", 0); store.completeDelivery(id, "accepted", "", "", 0);
            store.completeDelivery(id, "failed", "", "", 0); assertEquals("opened", store.delivery(id).orElseThrow().state());
        }
    }

    @Test void expiredBrowsersRetainTopicsAndLateFailuresCannotExpireRenewedMaterial() throws Exception
    {
        Path path = mDirectory.resolve("renew.sqlite"); TopicAlertStore store = store(path); var phone = browser("phone", "a"); store.saveDestination(phone);
        store.publish(topic(), "rule", "Rule", new AlertEvent("before", NOW, "call", Map.of()), "Title", "Body", "details", List.of(phone), NOW);
        long oldDelivery = store.pendingDeliveries(1, NOW).getFirst().id(); expire(store, phone);
        var restored = new TopicAlertStore(path).findBrowserByTokenHash(target(phone).manageTokenHash()).orElseThrow();
        assertTrue(target(restored).subscriptionExpired()); assertEquals(phone.topicIds(), restored.topicIds());
        assertTrue(store.pendingDeliveries(100, NOW).isEmpty()); assertEquals("expired", store.delivery(oldDelivery).orElseThrow().state());
        var fresh = restored.withBrowser(new NotificationDestination.Browser("https://example.test/push/new", target(restored).p256dh(), target(restored).auth(), target(restored).manageTokenHash(), false));
        store.saveDestination(fresh); assertFalse(target(store.destination(phone.id()).orElseThrow()).subscriptionExpired());
        assertFalse(expire(store, phone), "A late response for old material cannot expire the new browser");
        store.publish(topic(), "rule", "Rule", new AlertEvent("after", NOW + 1, "call", Map.of()), "Title", "Body", "details", List.of(fresh), NOW + 1);
        assertEquals(1, store.pendingDeliveries("direct", 100, NOW + 1).size()); assertEquals("expired", store.delivery(oldDelivery).orElseThrow().state());
        assertTrue(expire(store, fresh)); assertTrue(store.pendingDeliveries(100, NOW + 1).isEmpty());
    }

    @Test void representativeTopicMembershipHistoryAndDeliveryLookupsUseTheirIndexesAndPreservePendingSiblings() throws Exception
    {
        Path path = mDirectory.resolve("plans.sqlite"); store(path);
        try(Connection connection = SdrTrunkDatabase.open(path); Statement sql = connection.createStatement())
        {
            long before = allocated(connection); connection.setAutoCommit(false); insertDestinations(sql);
            sql.executeUpdate("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<1000) INSERT INTO topic_alert_message(id,rule_id,topic_id,topic_name,alert_name,title,body,click_action,event_type,created_at_ms,expires_at_ms) SELECT 'm'||i,'rule','fire','Fire','Rule name','Title',printf('%02048d',i),'details','call'," + NOW + "+i," + (NOW + 3_600_000) + " FROM n");
            sql.executeUpdate("INSERT INTO topic_alert_delivery(alert_id,destination_id,connector,state,attempts,next_at_ms,remote_id,error,updated_at_ms) SELECT 'm'||substr(id,2),id,'smtp','pending',0," + NOW + ",'',''," + NOW + " FROM notification_destination"); connection.commit();
            assertTrue(plan(connection, "SELECT v.id FROM notification_membership membership JOIN notification_destination v ON v.id=membership.destination_id WHERE membership.topic_id='fire' AND v.enabled=1 ORDER BY membership.destination_id LIMIT 100").contains("idx_notification_membership_topic"));
            String historyPlan = plan(connection, "SELECT id FROM topic_alert_message WHERE topic_id='fire' ORDER BY created_at_ms DESC,id LIMIT 100");
            assertTrue(historyPlan.contains("idx_topic_alert_message_topic_time")); assertFalse(historyPlan.contains("TEMP B-TREE"));
            assertTrue(plan(connection, "SELECT m.id FROM topic_alert_message m JOIN topic_alert_topic t ON t.id=m.topic_id WHERE m.id='m500' AND t.visible=1").contains("SEARCH m USING INDEX sqlite_autoindex_topic_alert_message_1"));
            assertTrue(plan(connection, "SELECT id FROM topic_alert_delivery WHERE destination_id='d500' ORDER BY id").contains("idx_topic_alert_delivery_destination"));
            assertTrue(plan(connection, "SELECT id FROM topic_alert_delivery WHERE connector='smtp' AND state IN ('pending','retry') AND next_at_ms<=" + NOW + " ORDER BY next_at_ms,id LIMIT 100").contains("idx_topic_alert_delivery_pending"));
            System.out.println("Alert storage sample: " + (allocated(connection) - before) + " allocated bytes for 1000 messages, destinations, memberships and pending deliveries");
            sql.executeUpdate("WITH RECURSIVE shift(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM shift WHERE n<19) INSERT INTO topic_alert_delivery(alert_id,destination_id,connector,state,attempts,next_at_ms,remote_id,error,updated_at_ms) SELECT 'm'||i,'d'||((i+n-1)%1000+1),'smtp','failed',1," + NOW + ",'',''," + NOW + " FROM (SELECT CAST(substr(id,2) AS INTEGER) i FROM notification_destination) CROSS JOIN shift"); connection.commit();
            var pending = new TopicAlertStore(path);
            assertEquals(100, pending.pendingDeliveries("smtp", 100, NOW).size());
            assertTrue(pending.pendingDeliveries("direct", 100, NOW).isEmpty());
            assertFalse(pending.publish(topic(), "rule", "Rule", new AlertEvent("overflow", NOW, "call", Map.of()), "Title", "Body", "details", List.of(pending.destination("d1").orElseThrow()), NOW), "Pending alerts and their completed siblings retain the delivery budget");
            sql.executeUpdate("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<2000) INSERT INTO topic_alert_message(id,rule_id,topic_id,topic_name,alert_name,title,body,click_action,event_type,created_at_ms,expires_at_ms) SELECT 'later'||i,'rule','fire','Fire','Rule name','Title','Body','details','call'," + NOW + "+10000+i," + (NOW + 3_600_000) + " FROM n");
            sql.executeUpdate("INSERT INTO topic_alert_delivery(alert_id,destination_id,connector,state,attempts,next_at_ms,remote_id,error,updated_at_ms) SELECT id,'d1','smtp','failed',1," + NOW + ",'',''," + NOW + " FROM topic_alert_message WHERE id LIKE 'later%'"); connection.commit(); pending.prune(NOW);
            assertEquals(20, pending.deliveriesForAlert("m1").size(), "Pending alert retains completed recipient siblings beyond history pruning"); assertTrue(pending.historyItem("m1").isPresent());
        }
    }
    private static void insertDestinations(Statement sql) throws Exception
    {
        sql.executeUpdate("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<1000) INSERT INTO notification_destination SELECT 'd'||i,'Email',1,'smtp',json_object('type','smtp','address','team'||i||'@example.test') FROM n");
        sql.executeUpdate("INSERT INTO notification_membership SELECT id,'fire' FROM notification_destination");
    }
    private TopicAlertStore store(Path path) throws Exception
    {
        SdrTrunkDatabaseStartup.createGlobalDatabase(path); var store = new TopicAlertStore(path); var config = store.configuration();
        store.updateConfiguration(new TopicAlertConfiguration(config.revision(), config.enabled(), config.senderLabel(), config.browserSiteUrl(), List.of(AlertTopic.administratorAlerts(), topic()), List.of(), false), config.revision()); return store;
    }
    private static AlertTopic topic() { return new AlertTopic("fire", "Fire", "", true, true, false); }
    private static NotificationDestination email(String id) { return new NotificationDestination(id, "Email", true, new NotificationDestination.Email(id + "@example.test"), List.of("fire")); }
    private static NotificationDestination browser(String id, String token) { return new NotificationDestination(id, "Browser", true, new NotificationDestination.Browser("https://example.test/push/old", "key", "auth", token.repeat(64), false), List.of("fire")); }
    private static NotificationDestination.Browser target(NotificationDestination value) { return (NotificationDestination.Browser)value.target(); }
    private static boolean expire(TopicAlertStore store, NotificationDestination value) throws Exception { var b = target(value); return store.markBrowserSubscriptionExpired(value.id(), b.endpoint(), b.p256dh(), b.auth()); }
    private static String plan(Connection connection, String query) throws Exception
    {
        StringBuilder result = new StringBuilder(); try(Statement sql = connection.createStatement(); var rows = sql.executeQuery("EXPLAIN QUERY PLAN " + query)) { while(rows.next()) result.append(rows.getString(4)).append('\n'); } return result.toString();
    }
    private static long allocated(Connection connection) throws Exception
    {
        try(Statement sql = connection.createStatement(); var rows = sql.executeQuery("SELECT page_count*page_size FROM pragma_page_count,pragma_page_size")) { rows.next(); return rows.getLong(1); }
    }
}
