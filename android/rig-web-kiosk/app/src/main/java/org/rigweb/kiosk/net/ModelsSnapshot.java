package org.rigweb.kiosk.net;

/**
 * Immutable snapshot of GET /api/models (contract: android/rig-web-kiosk/docs/API.md).
 *
 * The degraded server body ({@code {"current": "", "items": [], "speeds": [],
 * "error": ...}}) parses into an empty snapshot; the {@code error} marker is
 * intentionally not part of this class — the UI distinguishes "list could not
 * be read" by the empty shape plus the client's own error reporting.
 *
 * Pure JVM (no android.* imports).
 */
public final class ModelsSnapshot {

    /** Model id currently served by the engine; "" when none. Nullable. */
    public final String current;
    public final Item[] items;    // never null
    public final Speed[] speeds;  // never null

    public ModelsSnapshot(String current, Item[] items, Speed[] speeds) {
        this.current = current;
        this.items = items != null ? items : new Item[0];
        this.speeds = speeds != null ? speeds : new Speed[0];
    }

    /** One starter/model entry (starter/config keys are ignored). */
    public static final class Item {
        public final String id;      // nullable
        public final String name;    // nullable
        public final String family;  // nullable
        public final int context;
        public final int parallel;
        public final boolean running;

        public Item(String id, String name, String family,
                    int context, int parallel, boolean running) {
            this.id = id;
            this.name = name;
            this.family = family;
            this.context = context;
            this.parallel = parallel;
            this.running = running;
        }
    }

    /** One speed chip from the usage journal. */
    public static final class Speed {
        public final String model;   // nullable
        public final int requests;
        public final double tpsStream;
        public final double tps;
        public final boolean active;

        public Speed(String model, int requests,
                     double tpsStream, double tps, boolean active) {
            this.model = model;
            this.requests = requests;
            this.tpsStream = tpsStream;
            this.tps = tps;
            this.active = active;
        }
    }
}
