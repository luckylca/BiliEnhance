package io.github.luckylca.bilienhance.data.media;

/** Versioned Messenger boundary. Only opaque catalog routes and Android surfaces cross it. */
public final class CatalogEngineProtocol {
    private CatalogEngineProtocol() {}
    public static final int VERSION = 2;
    public static final int OPEN = 1, PLAY = 2, PAUSE = 3, SEEK = 4, SPEED = 5,
            SURFACE = 6, VOLUME = 7, RELEASE = 8;
    public static final int SNAPSHOT = 101, PREPARED = 102, FIRST_FRAME = 103,
            BUFFERING = 104, SEEK_COMPLETE = 105, ENDED = 106, ERROR = 107, SIZE = 108;
}
