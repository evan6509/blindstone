package com.evanchubbuck.blindstone;

import java.util.BitSet;

/** Immutable authorization for exactly 4096 blocks, indexed in vanilla X/Z/Y order. */
public final class SectionVisibility {
    public static final int BLOCK_COUNT = 4096;
    private static final SectionVisibility NONE = new SectionVisibility(new BitSet());
    private final BitSet revealed;

    private SectionVisibility(BitSet revealed) {
        if (revealed.length() > BLOCK_COUNT) throw new IllegalArgumentException("Mask exceeds a section");
        this.revealed = revealed;
    }

    public static SectionVisibility none() { return NONE; }

    public static SectionVisibility from(BitSet revealed) { return revealed.isEmpty() ? NONE : new SectionVisibility((BitSet) revealed.clone()); }

    public static int index(int x, int y, int z) {
        if ((x | y | z) < 0 || x > 15 || y > 15 || z > 15) {
            throw new IllegalArgumentException("Local coordinates must be in [0, 15]");
        }
        return (y << 8) | (z << 4) | x;
    }

    public boolean isRevealed(int x, int y, int z) { return revealed.get(index(x, y, z)); }

    /** Iterate authorized indices without copying or exposing mutable mask storage. */
    public int nextRevealedIndex(int fromIndex) { return revealed.nextSetBit(fromIndex); }

    @Override public boolean equals(Object other) {
        return this==other || other instanceof SectionVisibility mask && revealed.equals(mask.revealed);
    }
    @Override public int hashCode() { return revealed.hashCode(); }

    public int count() { return revealed.cardinality(); }

    /** Check sparse additions without constructing an intermediate union. */
    public boolean covers(SectionVisibility other) {
        if (this == other || other.revealed.isEmpty()) return true;
        if (revealed.length() < other.revealed.length()) return false;
        int size = other.count();
        if (size > 32) {
            int available = count();
            if (available <= size) return available == size && equals(other);
            return other.subtract(this) == NONE;
        }
        for (int bit = other.nextRevealedIndex(0); bit >= 0; bit = other.nextRevealedIndex(bit + 1))
            if (!revealed.get(bit)) return false;
        return true;
    }

    public SectionVisibility union(SectionVisibility other) {
        if (other.revealed.isEmpty() || equals(other)) return this;
        if (revealed.isEmpty()) return other;
        BitSet combined = (BitSet) revealed.clone();
        combined.or(other.revealed);
        return new SectionVisibility(combined);
    }

    public SectionVisibility subtract(SectionVisibility other) {
        if (this == other) return NONE;
        if (!revealed.intersects(other.revealed)) return this;
        BitSet remaining = (BitSet) revealed.clone();
        remaining.andNot(other.revealed);
        return remaining.isEmpty() ? NONE : new SectionVisibility(remaining);
    }
}
