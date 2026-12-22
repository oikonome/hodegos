package dev.hodegos.route;

/** What the rider wants a route to stay away from. Immutable. */
public final class RouteOptions {
    public static final RouteOptions DEFAULT = new RouteOptions(false, false, false);

    public final boolean avoidMotorways, avoidTolls, avoidUnpaved;

    public RouteOptions(boolean avoidMotorways, boolean avoidTolls, boolean avoidUnpaved) {
        this.avoidMotorways = avoidMotorways;
        this.avoidTolls = avoidTolls;
        this.avoidUnpaved = avoidUnpaved;
    }
}
