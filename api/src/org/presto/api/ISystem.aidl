package org.presto.api;

import org.presto.api.IControls;

/** The system app's side. Bind to action org.presto.api.SYSTEM in org.presto.system. */
interface ISystem {
    const int VERSION = 2;

    int version() = 1;

    /** The controls app announces itself; it is told of changes until it dies. */
    void attach(IControls controls) = 2;

    /** The server's settings document, as JSON; "{}" until there is one. */
    String settings() = 3;

    /**
     * The banner: a text that must stay on every screen, always; "" for none.
     * It is for notices that people near the phone must be able to see.
     */
    String persistentBanner() = 4;

    /**
     * Which banner is on the screen right now. To be called whenever a screen
     * comes to the front or the banner changes, and every 10 s while one is
     * there; "" when a screen shows none.
     */
    oneway void bannerShown(String text) = 5;

    /** Someone is using the screens: no restart for a while. */
    oneway void inUse() = 6;

    /** False until this phone has been approved. */
    boolean approved() = 7;

    /**
     * The room's lights, through the server: null reads their state, a JSON
     * command changes them. The state as JSON; null if the server can't be
     * reached. Waits for the network: never call it on the main thread.
     */
    String lights(String command) = 8;

    /**
     * One change to this phone's favorite playlists, which are part of the
     * settings: JSON with do (add, remove, move, rename), uri, for add and rename a name, and
     * place (from 0; for add it may be missing: at the end). "" when it is
     * done and settings() has it, "full" if there are too many, else
     * "failed". Waits for the network: never call it on the main thread.
     */
    String favorites(String command) = 9;
}
