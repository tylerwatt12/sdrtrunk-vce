/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.event;

/** Received location evidence. The inferred fix date is separate from the receive/event timestamp. */
public record LocationDetails(FixQuality quality, TimeStatus timeStatus, Integer secondsSinceMidnight,
                              Long inferredFixTimestampMs, long receivedTimestampMs, boolean dateInferred)
{
    public enum FixQuality
    {
        NO_FIX, GPS_FIX, DIFFERENTIAL_FIX, UNAVAILABLE;

        public boolean hasFix()
        {
            return this == GPS_FIX || this == DIFFERENTIAL_FIX;
        }
    }

    public enum TimeStatus { VALID, UNKNOWN, INVALID }
}
