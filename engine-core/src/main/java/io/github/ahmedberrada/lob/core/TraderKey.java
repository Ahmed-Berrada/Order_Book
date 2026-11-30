package io.github.ahmedberrada.lob.core;

/** A trader of a member, ordered by member then trader: the key of the engine's trader state (MB-005, MB-008). */
record TraderKey(long memberId, long traderId) implements Comparable<TraderKey> {

    @Override
    public int compareTo(TraderKey other) {
        int byMember = Long.compare(memberId, other.memberId);
        return byMember != 0 ? byMember : Long.compare(traderId, other.traderId);
    }
}
