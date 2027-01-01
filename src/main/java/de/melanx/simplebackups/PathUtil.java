package de.melanx.simplebackups;

import javax.annotation.Nonnull;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.function.BiConsumer;

public final class PathUtil {

    // Matches the POSIX SYMLOOP_MAX / Linux MAXSYMLINKS limit to guard against cyclic symlinks.
    private static final int MAX_SYMLINK_DEPTH = 40;

    private PathUtil() {}

    /**
     * Resolves symbolic links (and existing Windows directory junctions) along {@code path},
     * including intermediate symlinks and dangling symlinks whose target directory does not exist yet.
     * Preserves POSIX semantics by resolving symlinks before processing subsequent {@code ..} segments.
     *
     * @throws FileSystemLoopException if symbolic link resolution exceeds {@value #MAX_SYMLINK_DEPTH} hops
     */
    public static Path resolveSymlinks(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        return PathUtil.resolveSymlinks(path, new int[]{MAX_SYMLINK_DEPTH});
    }

    private static Path resolveSymlinks(Path path, int[] remainingHops) throws IOException {
        // Fast path: when the full target already exists, let the filesystem resolve all symlinks,
        // junctions, and relative segments directly.
        if (Files.exists(path)) {
            try {
                return path.toRealPath();
            } catch (IOException ignored) {
                // Fall through to component-by-component resolution (e.g. restricted permissions on target).
            }
        }

        Path abs = path.toAbsolutePath();
        Path root = abs.getRoot();
        Path current = root != null ? root : abs;

        for (Path component : abs) {
            String name = component.toString();
            if (name.equals(".")) {
                continue;
            }

            if (name.equals("..")) {
                Path parent = current.getParent();
                if (parent != null) {
                    current = parent;
                }
                continue;
            }

            Path candidate = current.resolve(component);
            if (Files.exists(candidate)) {
                try {
                    // Also resolves Windows NTFS directory junctions, which report isSymbolicLink() == false.
                    current = candidate.toRealPath();
                } catch (IOException ignored) {
                    if (Files.isSymbolicLink(candidate)) {
                        current = PathUtil.expandSymlink(current, candidate, remainingHops);
                    } else {
                        current = candidate;
                    }
                }
            } else if (Files.isSymbolicLink(candidate)) {
                current = PathUtil.expandSymlink(current, candidate, remainingHops);
            } else {
                current = candidate;
            }
        }

        return current;
    }

    private static Path expandSymlink(Path parentDir, Path symlink, int[] remainingHops) throws IOException {
        if (--remainingHops[0] < 0) {
            throw new FileSystemLoopException(symlink.toString());
        }

        Path linkTarget = Files.readSymbolicLink(symlink);
        // Path.resolve returns linkTarget directly when absolute and resolves against parentDir when relative.
        return PathUtil.resolveSymlinks(parentDir.resolve(linkTarget), remainingHops);
    }

    /**
     * Ensures {@code dir} exists as a directory, resolving symbolic links (including dangling symlinks
     * whose target directory has not yet been created) so {@link Files#createDirectories} does not fail
     * with {@link FileAlreadyExistsException} on symbolic link components.
     *
     * @return the resolved real path of the directory
     */
    public static Path ensureDirectories(Path dir) throws IOException {
        Path resolved = PathUtil.resolveSymlinks(dir);
        if (!Files.isDirectory(resolved)) {
            Files.createDirectories(resolved);
        }

        return resolved;
    }

    /**
     * Deletes a directory tree without following symbolic links or Windows directory junctions into
     * external directories. If {@code root} itself is a link/junction, only the link itself is removed.
     */
    public static void deleteDirectoryTreeSafely(Path root, BiConsumer<Path, IOException> onError) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }

        BasicFileAttributes rootAttrs = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (rootAttrs.isSymbolicLink() || rootAttrs.isOther()) {
            Files.deleteIfExists(root);
            return;
        }

        Files.walkFileTree(root, new SimpleFileVisitor<>() {

            @Nonnull
            @Override
            public FileVisitResult preVisitDirectory(@Nonnull Path dir, @Nonnull BasicFileAttributes attrs) {
                if (!dir.equals(root) && (attrs.isSymbolicLink() || attrs.isOther())) {
                    try {
                        Files.deleteIfExists(dir);
                    } catch (IOException e) {
                        onError.accept(dir, e);
                    }
                    return FileVisitResult.SKIP_SUBTREE;
                }

                return FileVisitResult.CONTINUE;
            }

            @Nonnull
            @Override
            public FileVisitResult visitFile(@Nonnull Path file, @Nonnull BasicFileAttributes attrs) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    onError.accept(file, e);
                }

                return FileVisitResult.CONTINUE;
            }

            @Nonnull
            @Override
            public FileVisitResult visitFileFailed(@Nonnull Path file, @Nonnull IOException exc) {
                // Dangling Windows junctions appear as directories but fail when opened as a directory stream;
                // remove the link entry itself without failing the tree deletion.
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (attrs.isSymbolicLink() || attrs.isOther()) {
                            Files.deleteIfExists(file);
                            return FileVisitResult.CONTINUE;
                        }
                    } catch (IOException ignored) {
                        // Report the original error below.
                    }
                }

                onError.accept(file, exc);
                return FileVisitResult.CONTINUE;
            }

            @Nonnull
            @Override
            public FileVisitResult postVisitDirectory(@Nonnull Path dir, IOException exc) {
                if (exc != null) {
                    onError.accept(dir, exc);
                }

                try {
                    Files.deleteIfExists(dir);
                } catch (IOException e) {
                    onError.accept(dir, e);
                }

                return FileVisitResult.CONTINUE;
            }
        });
    }
}
