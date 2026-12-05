/* Copyright (C) 2014-2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola;

import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWord;
import io.github.dsheirer.protocol.Protocol;

/** APX public reference 1.0 section 5.5; scoped to one processor reception lifetime. */
public class LCMotorolaTalkerAliasAssembler
{
    private final MotorolaAliasAssembly mAssembly = new MotorolaAliasAssembly(44, 0, 0, Protocol.APCO25);
    public void reset() { mAssembly.reset(); }

    public boolean add(LinkControlWord word, long timestamp)
    {
        if(word instanceof LCMotorolaTalkerAliasHeader header)
        {
            if(!header.hasValidHeaderCrc() || header.isEncrypted()) { reset(); return false; }
            return mAssembly.header(header.getFormatValue(), header.getSequence(), header.getBlockCount(),
                header.getTrailerLength(), header.getTalkgroup(), header.getMessage(), null, timestamp);
        }
        if(word instanceof LCMotorolaTalkerAliasDataBlock block)
        {
            if(block.getMessage().size() != 72 || block.isEncrypted()) { reset(); return false; }
            return mAssembly.block(block.getContinuationKind(), block.getSequence(), block.getBlockNumber(),
                block.getFragment(), timestamp);
        }
        return false;
    }

    public MotorolaTalkerAliasComplete assemble() { return mAssembly.assemble(); }
}
