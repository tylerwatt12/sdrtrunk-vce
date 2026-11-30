/*
 * *****************************************************************************
 * Copyright (C) 2014-2026 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * ****************************************************************************
 */

package io.github.dsheirer.health;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Predicate;

/**
 * The snapshots of the last half hour: enough to report any node's window after failed sends, up to the longest
 * window (NodeReporter.MAX_WINDOW_S).  Thread safe.
 */
public class HealthHistory
{
    /** How far back snapshots are kept. */
    public static final long KEEP_MS = 30 * 60 * 1000;

    /** Also bound memory if a clock repeats or a caller supplies snapshots faster than expected. */
    static final int MAX_SNAPSHOTS = 1802;

    private final Deque<HealthSnapshot> mSnapshots = new ArrayDeque<>();
    private HealthSnapshot mFirst;

    /**
     * Adds the latest snapshot, dropping those too old to need.
     */
    public synchronized void add(HealthSnapshot snapshot)
    {
        if(mFirst == null || mFirst.sinceMs() != snapshot.sinceMs())
        {
            mFirst = snapshot;
        }

        mSnapshots.addLast(snapshot);

        while(!mSnapshots.isEmpty() && (mSnapshots.size() > MAX_SNAPSHOTS ||
            mSnapshots.getFirst().timeMs() < snapshot.timeMs() - KEEP_MS))
        {
            mSnapshots.removeFirst();
        }
    }

    /**
     * The first snapshot of these totals, kept after it's too old to keep with the rest, or null when there is none
     * yet.  No node can have reported anything before it: snapshots start when the first node's reports do.
     */
    public synchronized HealthSnapshot first()
    {
        return mFirst;
    }

    /**
     * The latest snapshot, or null when there is none yet.
     */
    public synchronized HealthSnapshot latest()
    {
        return mSnapshots.peekLast();
    }

    /**
     * The last snapshot before a time, or null.
     */
    public synchronized HealthSnapshot before(long timeMs)
    {
        HealthSnapshot last = null;

        for(HealthSnapshot snapshot: mSnapshots)
        {
            if(snapshot.timeMs() >= timeMs)
            {
                break;
            }

            last = snapshot;
        }

        return last;
    }

    /** The first retained snapshot of a new collection period, and whether its counters started from zero. */
    public record CollectionStart(HealthSnapshot first, boolean fresh) {}

    /**
     * Finds the earliest unhandled collection change, including channel instances absent from the latest snapshot.
     * Changes first observed in the same snapshot are handled together.
     */
    public synchronized CollectionStart collectionStartAfter(long timeMs,
        Predicate<ChannelHealth.ChannelInfo> feeds)
    {
        for(HealthSnapshot snapshot: mSnapshots)
        {
            if(snapshot.timeMs() <= timeMs || snapshot.sinceMs() != mFirst.sinceMs()) continue;
            boolean found = false;
            boolean fresh = true;

            for(ChannelHealth.Totals totals: snapshot.channels())
            {
                if(totals.collecting() && totals.collectionSinceMs() > timeMs && feeds.test(totals.info()))
                {
                    found = true;
                    fresh &= totals.collectionEpoch() <= 1;
                }
            }

            if(found) return new CollectionStart(snapshot, fresh);
        }

        return null;
    }

    /**
     * The first snapshot at or after a time, or null.  A window that ended at a snapshot's time starts the next
     * window at exactly that snapshot.
     */
    public synchronized HealthSnapshot atOrAfter(long timeMs)
    {
        for(HealthSnapshot snapshot: mSnapshots)
        {
            if(snapshot.timeMs() >= timeMs)
            {
                return snapshot;
            }
        }

        return null;
    }
}
