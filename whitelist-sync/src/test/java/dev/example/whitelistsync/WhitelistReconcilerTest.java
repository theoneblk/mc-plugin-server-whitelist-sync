package dev.example.whitelistsync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class WhitelistReconcilerTest {

    private static final UUID A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID B = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private static final UUID C = UUID.fromString("00000000-0000-0000-0000-00000000000c");

    @Test
    void addsSharedPlayersMissingLocallyAndRemovesStaleOnes() {
        WhitelistReconciler.Plan plan = WhitelistReconciler.plan(
                Set.of(A),
                Set.of(B),
                Set.of(B)
        );

        assertEquals(List.of(A), plan.toAdd());
        assertEquals(List.of(B), plan.toRemove());
    }

    @Test
    void doesNotResurrectAPlayerRemovedDuringTheRoundTrip() {
        // A was whitelisted when the cycle started and is still in the shared
        // set (its tombstone is published next cycle). The admin removed A
        // while the database call was running.
        WhitelistReconciler.Plan plan = WhitelistReconciler.plan(
                Set.of(A),
                Set.of(A),
                Set.of()
        );

        assertEquals(List.of(), plan.toAdd());
        assertEquals(List.of(), plan.toRemove());
    }

    @Test
    void doesNotRemoveAPlayerAddedDuringTheRoundTrip() {
        // B was added by the admin during the round trip, so it is not in the
        // shared set yet. It must survive until the next cycle publishes it.
        WhitelistReconciler.Plan plan = WhitelistReconciler.plan(
                Set.of(),
                Set.of(),
                Set.of(B)
        );

        assertEquals(List.of(), plan.toAdd());
        assertEquals(List.of(), plan.toRemove());
    }

    @Test
    void removingTheLastPlayersElsewhereRemovesThemHere() {
        // Another server removed everybody. Keeping them here would publish
        // them again and undo the removal on every server.
        WhitelistReconciler.Plan plan = WhitelistReconciler.plan(
                Set.of(),
                Set.of(A, B),
                Set.of(A, B)
        );

        assertEquals(List.of(), plan.toAdd());
        // Set.of iteration order is not fixed, so compare as sets.
        assertEquals(Set.of(A, B), Set.copyOf(plan.toRemove()));
        assertEquals(2, plan.toRemove().size());
    }

    @Test
    void emptySharedSetWithAnEmptyLocalWhitelistIsAClearNotAWipe() {
        // Everybody was removed on this server and the tombstones are in.
        WhitelistReconciler.Plan plan = WhitelistReconciler.plan(
                Set.of(),
                Set.of(A),
                Set.of()
        );

        assertEquals(List.of(), plan.toAdd());
        assertEquals(List.of(), plan.toRemove());
    }

    @Test
    void localChangesAreTheAdditionsAndRemovalsSinceTheBaseline() {
        WhitelistReconciler.Plan plan = WhitelistReconciler.localChanges(
                Set.of(A, C),
                Set.of(A, B)
        );

        assertEquals(List.of(B), plan.toAdd());
        assertEquals(List.of(C), plan.toRemove());
    }

    @Test
    void localChangesAreEmptyWhenNothingChanged() {
        WhitelistReconciler.Plan plan = WhitelistReconciler.localChanges(
                Set.of(A),
                Set.of(A)
        );

        assertEquals(List.of(), plan.toAdd());
        assertEquals(List.of(), plan.toRemove());
    }

    @Test
    void removesPlayersTombstonedByAnotherServer() {
        // C was removed on another server. Its tombstone is in the shared set
        // as "inactive", so it is absent from shared and still local here.
        WhitelistReconciler.Plan plan = WhitelistReconciler.plan(
                Set.of(A),
                Set.of(A, C),
                Set.of(A, C)
        );

        assertEquals(List.of(), plan.toAdd());
        assertEquals(List.of(C), plan.toRemove());
    }
}
