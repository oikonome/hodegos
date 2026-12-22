package dev.hodegos.route;

/** Anything that can say which road lies at a place: one names pack ({@link Names}), or a directory of them ({@link NamePacks}). */
public interface NameSource {
    /**
     * @param bearing direction of travel in degrees clockwise from north
     * @param kind    the class of road expected there (a {@link Names} class constant), or {@link Names#ANY}
     * @return the road, or null when none is known there
     */
    Names.Hit lookup(double lat, double lon, double bearing, int kind);
}
