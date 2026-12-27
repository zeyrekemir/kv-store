package de.zeyrek.kv;

import java.io.IOException;

/** The stored bytes are not what was written. */
public final class CorruptionException extends IOException {

    private static final long serialVersionUID = 1L;

    CorruptionException(String message) {
        super(message);
    }
}
