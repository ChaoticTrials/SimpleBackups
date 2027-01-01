package de.melanx.simplebackups;

import de.melanx.simplebackups.compression.CompressionBase;
import de.melanx.simplebackups.config.LocalConfig;
import de.melanx.simplebackups.sbk.SbkWriter;

import javax.annotation.Nullable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Stream;

public class BackupChainManager {

    private static final Map<String, BackupChainManager> INSTANCES = new HashMap<>();
    private final List<BackupChain> chains = new ArrayList<>();
    private final String levelId;

    private BackupChainManager(String levelId) {
        this.levelId = levelId;
    }

    public static BackupChainManager get(String levelId) {
        return INSTANCES.computeIfAbsent(levelId, str -> {
            BackupChainManager manager = new BackupChainManager(str);
            manager.deleteUnfinishedArchives();
            manager.reloadAllChains();
            return manager;
        });
    }

    /**
     * SBK archives are written under a temporary name and renamed when complete. Files that still have that name were
     * left behind when the server stopped while writing them, and are never complete backups. Archives that are being
     * written right now are kept: a backup of another world can still be running, and with {@code createSubDirs}
     * disabled all worlds share one output folder.
     */
    private void deleteUnfinishedArchives() {
        Path outputPath = LocalConfig.getOutputPath(this.levelId);
        if (!Files.isDirectory(outputPath)) {
            return;
        }

        Path walkRoot;
        try {
            walkRoot = outputPath.toRealPath();
        } catch (IOException e) {
            SimpleBackups.LOGGER.warn("Failed to resolve backup directory \"{}\"", outputPath, e);
            return;
        }

        String suffix = CompressionBase.BackupFormat.SBK.getExtension() + SbkWriter.PART_SUFFIX;
        try (Stream<Path> stream = Files.walk(walkRoot)) {
            stream.filter(path -> path.getFileName().toString().endsWith(suffix)
                    && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && !SbkWriter.isBeingWritten(path)).forEach(path -> {
                try {
                    Files.delete(path);
                    SimpleBackups.LOGGER.warn("Deleted unfinished backup file \"{}\", left behind when the server stopped while writing it", path);
                } catch (IOException e) {
                    SimpleBackups.LOGGER.warn("Failed to delete unfinished backup file \"{}\"", path, e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            // e.g. a folder removed while walking; nothing depends on the cleanup
            SimpleBackups.LOGGER.warn("Failed to look for unfinished backup files in \"{}\"", outputPath, e);
        }
    }

    public void addChain(BackupChain chain) {
        try {
            PathUtil.ensureDirectories(chain.getParentFolder());
            chain.writeMetadata();
            this.chains.add(chain);
            this.chains.sort(Comparator.comparingLong(BackupChain::getLastUpdated));
        } catch (IOException e) {
            throw new RuntimeException("Failed to create new backup chain", e);
        }
    }

    public BackupChain createChain(String baseName) {
        return this.createChain(baseName, LocalConfig.getBackupFormat());
    }

    public BackupChain createChain(String baseName, CompressionBase.BackupFormat format) {
        Path chainDir = LocalConfig.getOutputPath(this.levelId).resolve(baseName);
        Path backupFilePath = Paths.get("full" + format.getExtension());
        BackupChain backupChain = new BackupChain(chainDir, backupFilePath, LocalConfig.backupType(), format);

        this.addChain(backupChain);
        return backupChain;
    }

    public void removeChain(BackupChain chain) {
        this.chains.remove(chain);
        chain.deleteFiles();
    }

    public List<BackupChain> getChains() {
        return new LinkedList<>(this.chains);
    }

    public BackupChain getFirstChain() {
        return this.chains.getFirst();
    }

    @Nullable
    public BackupChain getLatestChain() {
        if (this.chains.isEmpty()) {
            return null;
        }

        return this.chains.getLast();
    }

    public long getFileSize() {
        return this.chains.stream().mapToLong(BackupChain::getFileSize).sum();
    }

    public void reloadAllChains() {
        List<BackupChain> chains = new ArrayList<>();
        try {
            Path outputPath = LocalConfig.getOutputPath(this.levelId);
            if (!Files.isDirectory(outputPath)) {
                this.chains.clear();
                return;
            }

            Path walkRoot = outputPath.toRealPath();
            try (Stream<Path> stream = Files.walk(walkRoot)) {
                stream.filter(dir -> Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)).forEach(dir -> {
                    if (Files.isRegularFile(dir.resolve(BackupChain.METADATA_FILE))) {
                        BackupChain backupChain = BackupChain.readMetadata(dir);
                        if (backupChain != null) {
                            chains.add(backupChain);
                        }
                    }
                });
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to reload backup chains for " + this.levelId, e);
        }

        this.chains.clear();
        this.chains.addAll(chains);
        this.chains.sort(Comparator.comparingLong(BackupChain::getLastUpdated));
    }
}
