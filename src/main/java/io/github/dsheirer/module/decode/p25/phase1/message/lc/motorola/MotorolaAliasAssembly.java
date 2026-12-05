/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola;

import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25Talkgroup;
import io.github.dsheirer.protocol.Protocol;

/** Bounded kind/sequence candidates, scoped by the owning processor's carrier/call/slot resets. */
public final class MotorolaAliasAssembly
{
    private static final long MAXIMUM_AGE_MS = 10_000;
    private final Candidate[] mCandidates = new Candidate[32];
    private final CompletionKey[] mLastCompleted = new CompletionKey[2];
    private final int mFragmentBits;
    private final int mHeaderBits;
    private final int mMaximumBlocks;
    private final int mTimeslot;
    private final Protocol mProtocol;
    private MotorolaTalkerAliasComplete mComplete;

    public MotorolaAliasAssembly(int fragmentBits, int headerBits, int timeslot, Protocol protocol)
    {
        mFragmentBits = fragmentBits;
        mHeaderBits = headerBits;
        mMaximumBlocks = (MotorolaTalkerAliasPayload.MAXIMUM_PAYLOAD_BITS + 15 * 8 - headerBits + fragmentBits - 1) /
            fragmentBits;
        mTimeslot = timeslot;
        mProtocol = protocol;
    }

    public void reset()
    {
        java.util.Arrays.fill(mCandidates, null);
        java.util.Arrays.fill(mLastCompleted, null);
        mComplete = null;
    }

    public boolean header(int format, int sequence, int count, int trailer, APCO25Talkgroup group,
                          BinaryMessage rawHeader, BinaryMessage firstSlice, long timestamp)
    {
        int key = (format & 1) * 16 + sequence;
        expire(timestamp);
        if(count < 1 || count > mMaximumBlocks) { mCandidates[key] = null; return false; }
        Candidate candidate = mCandidates[key];
        if(candidate != null && candidate.header != null && !candidate.header.equals(rawHeader)) candidate = null;
        if(candidate == null) mCandidates[key] = candidate = new Candidate(timestamp);
        if(timestamp < candidate.started) return false;
        candidate.header = rawHeader;
        candidate.firstSlice = firstSlice;
        candidate.format = format;
        candidate.count = count;
        candidate.trailer = trailer;
        candidate.group = group;
        candidate.last = timestamp;
        for(int index = count; index < mMaximumBlocks; index++) candidate.blocks[index] = null;
        return complete(key, candidate);
    }

    public boolean block(int kind, int sequence, int ordinal, BinaryMessage slice, long timestamp)
    {
        expire(timestamp);
        int key = kind * 16 + sequence;
        if(ordinal < 1 || ordinal > mMaximumBlocks) return false;
        Candidate candidate = mCandidates[key];
        if(candidate == null) mCandidates[key] = candidate = new Candidate(timestamp);
        if(timestamp < candidate.started || candidate.header != null && ordinal > candidate.count) return false;
        BinaryMessage previous = candidate.blocks[ordinal - 1];
        if(previous != null && !previous.equals(slice) && !candidate.failedCrc)
        {
            //Before a complete failed CRC there is no evidence that this is a repair of the same body.
            mCandidates[key] = null;
            return false;
        }
        //Following a complete CRC failure, replace the whole slice. Never OR old and new boundary nibbles.
        candidate.blocks[ordinal - 1] = slice;
        candidate.last = timestamp;
        return complete(key, candidate);
    }

    private boolean complete(int key, Candidate candidate)
    {
        if(candidate.header == null) return false;
        for(int index = 0; index < candidate.count; index++) if(candidate.blocks[index] == null) return false;
        int bits = mHeaderBits + candidate.count * mFragmentBits;
        CorrectedBinaryMessage assembled = new CorrectedBinaryMessage(bits);
        if(candidate.firstSlice != null) assembled.load(0, candidate.firstSlice);
        for(int index = 0; index < candidate.count; index++)
            assembled.load(mHeaderBits + index * mFragmentBits, candidate.blocks[index]);
        mComplete = new MotorolaTalkerAliasComplete(assembled, candidate.group, key & 15, mTimeslot, candidate.last,
            mProtocol, candidate.format, candidate.trailer);
        if(mComplete.hasValidPayloadCrc())
        {
            int kind = key >>> 4;
            for(int index = kind * 16; index < (kind + 1) * 16; index++) mCandidates[index] = null;
            CompletionKey completion = new CompletionKey(candidate.format, key & 15, (bits + 7) / 8,
                mComplete.getPayloadCrc());
            if(completion.equals(mLastCompleted[kind]))
            {
                mComplete = null;
                return false;
            }
            mLastCompleted[kind] = completion;
        }
        else candidate.failedCrc = true; //A corrected retransmission may repair this same bounded candidate.
        return true;
    }

    public MotorolaTalkerAliasComplete assemble()
    {
        if(mComplete == null) throw new IllegalStateException("No complete Motorola content");
        MotorolaTalkerAliasComplete result = mComplete;
        mComplete = null;
        return result;
    }

    private void expire(long timestamp)
    {
        for(int index = 0; index < mCandidates.length; index++)
            if(mCandidates[index] != null && timestamp - mCandidates[index].started > MAXIMUM_AGE_MS)
                mCandidates[index] = null;
    }

    private record CompletionKey(int format, int sequence, int octets, int crc) {}

    private final class Candidate
    {
        final BinaryMessage[] blocks = new BinaryMessage[mMaximumBlocks];
        final long started;
        long last;
        BinaryMessage header;
        BinaryMessage firstSlice;
        int format;
        int count;
        int trailer;
        boolean failedCrc;
        APCO25Talkgroup group;
        Candidate(long timestamp) { started = timestamp; last = timestamp; }
    }
}
