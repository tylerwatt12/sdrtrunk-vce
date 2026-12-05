/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25;

import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.identifier.IdentifierCollection;
import io.github.dsheirer.identifier.alias.P25TalkerAliasIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25FullyQualifiedRadioIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25Talkgroup;
import java.time.Duration;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class P25MotorolaAliasNonblockingTest
{
    @Test
    void optionalAliasCannotWaitForAContendedCallTracker() throws Exception
    {
        var channel = new Channel("Synthetic alias contention", Channel.ChannelType.TRAFFIC);
        var manager = new P25TrafficChannelManager(channel);
        var field = P25TrafficChannelManager.class.getDeclaredField("mLock");
        field.setAccessible(true);
        var lock = (ReentrantLock)field.get(manager);
        var radio = APCO25FullyQualifiedRadioIdentifier.createFrom(0x010203, 0xABCDE, 0x123, 0x010203);
        var group = APCO25Talkgroup.create(0x2345);
        var alias = P25TalkerAliasIdentifier.create("LAB");
        lock.lock();
        try
        {
            assertTimeoutPreemptively(Duration.ofSeconds(1), () ->
            {
                manager.processP1MotorolaTalkerAlias(851_000_000, radio, group, alias,
                    new IdentifierCollection(), 1000);
                manager.processP2MotorolaTalkerAlias(851_000_000, 2, radio, group, alias,
                    new IdentifierCollection(), 1000);
            });
        }
        finally { lock.unlock(); }
    }
}
