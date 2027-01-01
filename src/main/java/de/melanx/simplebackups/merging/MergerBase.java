package de.melanx.simplebackups.merging;

import com.google.common.collect.ImmutableList;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import de.melanx.simplebackups.BackupChain;
import de.melanx.simplebackups.PathUtil;
import de.melanx.simplebackups.SimpleBackups;
import de.melanx.simplebackups.compression.CompressionBase;
import de.melanx.simplebackups.config.LocalConfig;
import de.melanx.simplebackups.sbk.SbkWriter;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

public abstract class MergerBase {

    // Only one merge at a time. Not stored with the world, so it cannot stay set after a crash or restart
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final String MERGED_BACKUP_PREFIX = "merged_backup-";

    protected final BackupChain chain;
    protected final CommandContext<CommandSourceStack> commandContext;
    private final List<Path> archiveFiles = new ArrayList<>();
    private Path mergedBackupPath;

    public MergerBase(BackupChain chain, CommandContext<CommandSourceStack> commandContext) {
        this.chain = chain;
        this.commandContext = commandContext;
    }

    public void merge() throws CommandSyntaxException {
        if (!RUNNING.compareAndSet(false, true)) {
            throw new SimpleCommandExceptionType(Component.translatable("simplebackups.commands.is_merging")).create();
        }

        try {
            this.collectFiles();
            // the thread clears the flag when it is done
            new MergingThread(this.commandContext).start();
        } catch (Throwable t) {
            RUNNING.set(false);
            throw t;
        }
    }

    protected abstract void mergeFiles(Function<Exception, IllegalStateException> onError);

    protected abstract CompressionBase.BackupFormat getFormat();

    protected List<Path> getArchiveFiles() {
        return ImmutableList.copyOf(this.archiveFiles);
    }

    /**
     * @return the directory the merged archive is written to
     */
    protected Path outputDirectory() {
        return MergerBase.mainBackupsDir();
    }

    /**
     * The path is only generated once, so the file that is written and the path that is reported are the same.
     */
    protected Path mergedBackupPath() {
        if (this.mergedBackupPath == null) {
            this.mergedBackupPath = this.outputDirectory().resolve(MERGED_BACKUP_PREFIX + UUID.randomUUID() + this.chain.getFormat().getExtension());
        }

        return this.mergedBackupPath;
    }

    /**
     * Writes the merged backup under a temporary name and gives it its final name only once it is complete and on
     * disk; if writing fails, the temporary file is deleted. So a failed merge, or a crash during one, cannot leave a
     * file behind that looks like a backup.
     *
     * @param writer writes the archive to the stream; it may close the stream
     */
    protected void writeMergedBackup(ArchiveWriter writer) throws IOException {
        Path target = this.mergedBackupPath();
        Path parent = target.getParent();
        if (parent != null) {
            PathUtil.ensureDirectories(parent);
        }

        Path partFile = SbkWriter.partFile(target);
        try {
            // its own resource, so it is closed even if wrapping it fails
            try (OutputStream out = Files.newOutputStream(partFile)) {
                writer.write(out);
            }

            try (FileChannel channel = FileChannel.open(partFile, StandardOpenOption.WRITE)) {
                channel.force(true);
            }

            SbkWriter.moveIntoPlace(partFile, target);
        } catch (Throwable t) {
            try {
                Files.deleteIfExists(partFile);
            } catch (IOException e) {
                t.addSuppressed(e);
            }

            throw t;
        }
    }

    /**
     * Merged backups are written under a temporary name, see {@link #writeMergedBackup}. Files that still have that
     * name were left behind when the game stopped during a merge, and are never complete backups. Called when a server
     * starts, before a merge can be started on it; skipped while a merge started on an earlier server of this game is
     * still running.
     */
    public static void deleteUnfinishedMerges() {
        if (RUNNING.get()) {
            return;
        }

        Path dir = MergerBase.mainBackupsDir();
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }

        // only the merged backups themselves: with createSubDirs disabled, this is the folder above the backups
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, MERGED_BACKUP_PREFIX + "*" + SbkWriter.PART_SUFFIX)) {
            for (Path path : stream) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }

                try {
                    Files.delete(path);
                    SimpleBackups.LOGGER.warn("Deleted unfinished merged backup \"{}\", left behind when the game stopped while writing it", path);
                } catch (IOException e) {
                    SimpleBackups.LOGGER.warn("Failed to delete unfinished merged backup \"{}\"", path, e);
                }
            }
        } catch (IOException e) {
            SimpleBackups.LOGGER.warn("Failed to look for unfinished merged backups in \"{}\"", dir, e);
        }
    }

    protected static Path mainBackupsDir() {
        return LocalConfig.getOutputPath("ignore").getParent();
    }

    public void collectFiles() throws CommandSyntaxException {
        switch(this.chain.getBackupType()) {
            case FULL_BACKUPS -> {
                throw new SimpleCommandExceptionType(Component.translatable("simplebackups.commands.full_backups_chain")).create();
            }
            case INCREMENTAL -> {
                this.archiveFiles.add(this.chain.getFullBackup());
                this.archiveFiles.addAll(this.chain.getChildren());
            }
            case DIFFERENTIAL -> {
                this.archiveFiles.add(this.chain.getFullBackup());
                // a chain without children only has its full backup so far
                if (!this.chain.getChildren().isEmpty()) {
                    this.archiveFiles.add(this.chain.getChildren().getLast());
                }
            }
        }
    }

    protected Path getLatestModifiedFile(Path existingFile, Path newFile) {
        try {
            FileTime existingFileTime = Files.getLastModifiedTime(existingFile);
            FileTime newFileTime = Files.getLastModifiedTime(newFile);
            return existingFileTime.compareTo(newFileTime) > 0 ? existingFile : newFile;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @FunctionalInterface
    protected interface ArchiveWriter {

        void write(OutputStream out) throws IOException;
    }

    private class MergingThread extends Thread {

        private final CommandContext<CommandSourceStack> commandContext;

        public MergingThread(CommandContext<CommandSourceStack> commandContext) {
            this.commandContext = commandContext;
        }

        @Override
        public void run() {
            try {
                Path mainBackupsDir = MergerBase.this.outputDirectory();
                Path mergedBackupPath = MergerBase.this.mergedBackupPath();
                try {
                    MergerBase.this.mergeFiles(e -> new IllegalStateException("Error while processing backups", e));
                } catch (Exception e) {
                    SimpleBackups.LOGGER.error("Error merging backups", e);
                    this.commandContext.getSource().sendFailure(Component.translatable("simplebackups.commands.error", e.getMessage()));
                    return;
                }

                Path displayBase = mainBackupsDir != null ? mainBackupsDir.getParent() : null;
                String displayPath = displayBase != null ? displayBase.relativize(mergedBackupPath).toString() : mergedBackupPath.toString();
                this.commandContext.getSource().sendSuccess(() -> Component.translatable("simplebackups.commands.finished", displayPath), false);
            } finally {
                RUNNING.set(false);
            }
        }
    }
}
