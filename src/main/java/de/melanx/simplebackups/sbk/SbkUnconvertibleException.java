package de.melanx.simplebackups.sbk;

import java.io.IOException;

/**
 * Thrown while preprocessing a file that is not damaged but uses a form the preprocessing cannot handle,
 * for example a region file with chunks stored in external {@code .mcc} files. The writer stores such files
 * unmodified without warning about them, as this is expected to happen on every backup.
 */
@Deprecated(forRemoval = true)
final class SbkUnconvertibleException extends IOException {

    SbkUnconvertibleException(String message) {
        super(message);
    }
}
