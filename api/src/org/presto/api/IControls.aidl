package org.presto.api;

/** The controls app's side. */
interface IControls {
    const int VERSION = 1;

    int version() = 1;

    /** Settings or the banner changed: read them again. */
    oneway void changed() = 2;

    /** A server message for the controls app. Null when it was handled, else why not. */
    String message(String type, String body) = 3;

    /** JSON for the status report; null for nothing. */
    String status() = 4;
}
