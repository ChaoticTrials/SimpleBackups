package de.melanx.simplebackups.sbk;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Decides what happens when {@link SbkWriter} cannot read one of the files it was given, for example because of
 * missing permissions, a file locked by another process, or a file that was deleted meanwhile.
 */
@FunctionalInterface
@Deprecated(forRemoval = true)
public interface SbkReadErrorHandler {

    /**
     * Aborts the archive on any file that cannot be read.
     */
    SbkReadErrorHandler FAIL = (file, e) -> {
        throw new IOException("Failed to read file: " + file, e);
    };

    /**
     * Returning normally leaves the file out of the archive; throwing aborts the whole archive.
     */
    void handle(Path file, IOException e) throws IOException;
}
