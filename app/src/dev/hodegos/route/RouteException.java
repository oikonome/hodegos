package dev.hodegos.route;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A route could not be computed, and why. The message never holds a position. */
public final class RouteException extends Exception {
    private static final long serialVersionUID = 1L;

    public enum Reason {
        /** Map data for the area is not on the phone: {@link #missingTiles} says which files. */
        NO_DATA,
        /** The data is there but no road connects the two places (or one is too far from any road). */
        NO_ROUTE,
        /** Took longer than the router allows. */
        TIMEOUT,
        /** {@link Router#cancel()} was called. */
        CANCELLED,
        /** Anything else: bad input, a damaged file, out of memory. */
        ERROR
    }

    public final Reason reason;
    /** For NO_DATA: the routing tiles to download ("E5_N45"), never null. */
    public final transient List<String> missingTiles;

    public RouteException(Reason reason, String message) { this(reason, message, null); }

    public RouteException(Reason reason, String message, List<String> missingTiles) {
        super(message);
        this.reason = reason;
        this.missingTiles = missingTiles == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(missingTiles));
    }
}
