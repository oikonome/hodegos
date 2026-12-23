package dev.hodegos.route;

/** What the rider wants a route to stay away from. Immutable. */
public final class RouteOptions {
    public static final RouteOptions DEFAULT = new RouteOptions(false, false, false);

    public final boolean avoidMotorways, avoidTolls, avoidUnpaved;

    /** Only within the router: the rider is on a toll road, so with avoidTolls such roads are left soon rather than ruled out. */
    final boolean leavingTolls;

    public RouteOptions(boolean avoidMotorways, boolean avoidTolls, boolean avoidUnpaved) { this(avoidMotorways, avoidTolls, avoidUnpaved, false); }

    private RouteOptions(boolean avoidMotorways, boolean avoidTolls, boolean avoidUnpaved, boolean leavingTolls) {
        this.leavingTolls = leavingTolls;
        this.avoidMotorways = avoidMotorways;
        this.avoidTolls = avoidTolls;
        this.avoidUnpaved = avoidUnpaved;
    }

    RouteOptions leavingTolls() { return new RouteOptions(avoidMotorways, avoidTolls, avoidUnpaved, true); }
}
