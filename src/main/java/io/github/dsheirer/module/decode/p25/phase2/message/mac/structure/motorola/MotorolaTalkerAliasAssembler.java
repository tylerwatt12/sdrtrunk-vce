/* Copyright (C) 2014-2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola;

import io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola.MotorolaAliasAssembly;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola.MotorolaTalkerAliasComplete;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.MacStructure;
import io.github.dsheirer.protocol.Protocol;

/** APX public reference 1.0 section 4.7; one assembler per physical slot and reception lifetime. */
public class MotorolaTalkerAliasAssembler
{
    private final MotorolaAliasAssembly mAssembly;
    public MotorolaTalkerAliasAssembler(int timeslot)
    {
        mAssembly = new MotorolaAliasAssembly(100, 64, timeslot, Protocol.APCO25_PHASE2);
    }
    public void reset() { mAssembly.reset(); }
    public boolean add(MacStructure structure, long timestamp)
    {
        if(structure instanceof MotorolaTalkerAliasHeader header)
        {
            if(header.getMessage().size() - header.getOffset() < 136) { reset(); return false; }
            return mAssembly.header(header.getFormatValue(), header.getSequence(), header.getBlockCount(),
                header.getTrailerLength(), header.getTalkgroup(),
                header.getMessage().getSubMessage(header.getOffset(), header.getOffset() + 136),
                header.getFragment(), timestamp);
        }
        if(structure instanceof MotorolaTalkerAliasDataBlock block)
        {
            if(block.getMessage().size() - block.getOffset() < 136) { reset(); return false; }
            return mAssembly.block(block.getContinuationKind(), block.getSequence(), block.getBlockNumber(),
                block.getFragment(), timestamp);
        }
        return false;
    }
    public MotorolaTalkerAliasComplete assemble() { return mAssembly.assemble(); }
}
