/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.reference;

/** TIA-102.BAEB-C section 6.2.5, Table 20: interface is bits b2..b0; scan mode is separate bit b3. */
public enum MDPConfigurationOption
{
    UNKNOWN_INTERFACE("UNKNOWN INTERFACE", 0),
    INTERNAL("INTERNAL INTERFACE", 1),
    MDP_SLIP("MDP SLIP", 2),
    MDP_PPP("MDP PPP", 3),
    UNKNOWN("UNKNOWN", -1);

    private final String mLabel;
    private final int mValue;

    MDPConfigurationOption(String label, int value)
    {
        mLabel = label;
        mValue = value;
    }

    public String getLabel() { return mLabel; }
    public int getValue() { return mValue; }
    public static MDPConfigurationOption fromValue(int value)
    {
        return switch(value)
        {
            case 0 -> UNKNOWN_INTERFACE;
            case 1 -> INTERNAL;
            case 2 -> MDP_SLIP;
            case 3 -> MDP_PPP;
            default -> UNKNOWN;
        };
    }
}
