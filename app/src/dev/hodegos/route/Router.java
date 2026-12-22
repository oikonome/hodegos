package dev.hodegos.route;

/** Computes a route between two places. Implementations: {@link BRouterRouter} (offline). */
public interface Router {
    /**
     * Blocks until the route is found or has failed; call it from a worker thread.
     *
     * @param startHeadingOrNull direction of travel at the start in degrees clockwise from north (a reroute
     *                           while riding: the new route should not begin with a U-turn), or null
     */
    Route route(double fromLat, double fromLon, double toLat, double toLon, RouteOptions options, Double startHeadingOrNull)
            throws RouteException;

    /** Abort the route() call that is running, if any (it then throws CANCELLED). Any thread; must return at once. */
    void cancel();
}
