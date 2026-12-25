package dev.example.whitelistsync;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Decides which local whitelist changes to apply after the shared set has been
 * fetched. Kept free of Bukkit types so it can be unit tested.
 */
final class WhitelistReconciler {

    /**
     * UUIDs to whitelist ({@code toAdd}) and to un-whitelist ({@code toRemove}).
     */
    record Plan(List<UUID> toAdd, List<UUID> toRemove) {
    }

    private WhitelistReconciler() {
    }

    /**
     * @param baseline the shared whitelist applied by the last completed cycle
     * @param snapshot the local whitelist when the cycle started
     * @return the local additions ({@code toAdd}) and removals
     * ({@code toRemove}) since the baseline, to publish
     */
    static Plan localChanges(Set<UUID> baseline, Set<UUID> snapshot) {
        List<UUID> added = new ArrayList<>();
        List<UUID> removed = new ArrayList<>();

        for (UUID uuid : snapshot) {
            if (!baseline.contains(uuid)) {
                added.add(uuid);
            }
        }

        for (UUID uuid : baseline) {
            if (!snapshot.contains(uuid)) {
                removed.add(uuid);
            }
        }

        return new Plan(added, removed);
    }

    /**
     * @param shared the active shared whitelist fetched this cycle
     * @param localAtStart local whitelist when the cycle started, which the
     * publish step worked from
     * @param localNow local whitelist now, on the main thread, after the
     * database round trip
     * @return the changes to apply. Admin edits made during the round trip are
     * left alone; the next cycle publishes them.
     */
    static Plan plan(
            Set<UUID> shared,
            Set<UUID> localAtStart,
            Set<UUID> localNow
    ) {
        List<UUID> toAdd = new ArrayList<>();
        List<UUID> toRemove = new ArrayList<>();

        for (UUID uuid : shared) {
            // Already whitelisted, or removed here during the round trip. A
            // removal is published by the next cycle, so do not undo it now.
            if (!localNow.contains(uuid) && !localAtStart.contains(uuid)) {
                toAdd.add(uuid);
            }
        }

        for (UUID uuid : localNow) {
            // Added here during the round trip. Keep it; the next cycle
            // publishes it.
            if (!shared.contains(uuid) && localAtStart.contains(uuid)) {
                toRemove.add(uuid);
            }
        }

        return new Plan(toAdd, toRemove);
    }
}
