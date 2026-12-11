package club.pigeon.domain;

import club.pigeon.domain.Events.RingReplaced;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Bird identity from {@code ring_replaced} events. Replacements carry no timestamp, so only the relation
 * "these rings were worn by the same bird" is used: rings form connected components (union-find).
 * That is independent of delivery order and handles chains, reverse order, duplicates and cycles.
 * Conflicting successors/predecessors are still merged (a physical ring belongs to one bird) and reported.
 */
public final class RingIdentity {

    private final Map<String, String> parent = new HashMap<>();
    private final List<String> anomalies = new ArrayList<>();

    public RingIdentity(List<RingReplaced> replacements) {
        Set<RingReplaced> distinct = new LinkedHashSet<>(replacements);
        Map<String, Set<String>> successors = new HashMap<>();
        Map<String, Set<String>> predecessors = new HashMap<>();
        for (RingReplaced r : distinct) {
            successors.computeIfAbsent(r.oldRing(), k -> new TreeSet<>()).add(r.newRing());
            predecessors.computeIfAbsent(r.newRing(), k -> new TreeSet<>()).add(r.oldRing());
            if (!union(r.oldRing(), r.newRing())) {
                anomalies.add("ring replacement %s -> %s is redundant or closes a cycle (rings were already linked)".formatted(r.oldRing(), r.newRing()));
            }
        }
        successors.forEach((ring, next) -> {
            if (next.size() > 1) {
                anomalies.add("ring %s replaced by several rings %s".formatted(ring, next));
            }
        });
        predecessors.forEach((ring, prev) -> {
            if (prev.size() > 1) {
                anomalies.add("ring %s replaces several rings %s".formatted(ring, prev));
            }
        });
    }

    /** Canonical identity of a ring: the lexicographically smallest ring of its component. */
    public String birdOf(String ring) {
        String root = ring;
        while (parent.containsKey(root) && !parent.get(root).equals(root)) {
            root = parent.get(root);
        }
        return root;
    }

    public boolean sameBird(String a, String b) {
        return birdOf(a).equals(birdOf(b));
    }

    /** @return false if a and b were already connected (cycle or redundant link). */
    private boolean union(String a, String b) {
        String ra = birdOf(a);
        String rb = birdOf(b);
        parent.putIfAbsent(ra, ra);
        parent.putIfAbsent(rb, rb);
        if (ra.equals(rb)) {
            return false;
        }
        // keep the smallest ring as root: deterministic canonical id regardless of insertion order
        if (ra.compareTo(rb) < 0) {
            parent.put(rb, ra);
        } else {
            parent.put(ra, rb);
        }
        return true;
    }

    public List<String> anomalies() {
        return List.copyOf(anomalies);
    }
}
