package net.thenextlvl.worlds;

import net.kyori.adventure.key.Key;
import net.thenextlvl.worlds.event.WorldActionScheduledEvent;
import org.bukkit.World;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

@NullMarked
public class SimpleBackupProvider implements BackupProvider {
    private static final BackupProvider INSTANCE = new SimpleBackupProvider();
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")
            .withZone(ZoneId.systemDefault());
    private final WorldsPlugin plugin = WorldsPlugin.getPlugin(WorldsPlugin.class);

    @Override
    public CompletableFuture<Backup> backup(final World world, @Nullable final String name) {
        return CompletableFuture.supplyAsync(() -> createBackup(world.getWorldPath(), world.key(), name));
    }

    Backup backupNow(final Key key, final Path worldDirectory, @Nullable final String name) {
        return createBackup(worldDirectory, key, name);
    }

    @Override
    public CompletableFuture<World> restore(final World world, final Backup backup) {
        final var worldKey = world.key();
        return plugin.unload(world, true).thenComposeAsync(success -> {
            if (!success) {
                return CompletableFuture.failedFuture(new WorldOperationException(
                        WorldOperationException.Reason.UNLOAD_FAILED
                ).key(worldKey));
            }
            restoreNow(worldKey, backup);
            plugin.getScheduler().cancel(worldKey, WorldActionScheduledEvent.ActionType.RESTORE_BACKUP);
            return plugin.load(worldKey);
        });
    }

    @Override
    public void restoreNow(final Key key, final Backup backup) {
        if (!(backup instanceof final FileBackup fileBackup))
            throw new IllegalStateException("Tried to restore backup from different provider");
        try {
            restoreBackup(key, fileBackup.path());
        } catch (final IOException e) {
            throw new WorldOperationException(
                    WorldOperationException.Reason.BACKUP_RESTORE_FAILED,
                    e
            ).key(key).backup(backup.name());
        }
    }

    @Override
    public CompletableFuture<Stream<Backup>> listBackups() {
        final var worlds = plugin.getServer().getWorlds();
        return CompletableFuture.completedFuture(worlds.stream().map(World::key)
                .flatMap(this::listBackupFiles)
                .sorted(Comparator.comparing(Backup::createdAt).reversed()));
    }

    @Override
    public CompletableFuture<Stream<Backup>> listBackups(final Key world) {
        return CompletableFuture.completedFuture(listBackupFiles(world));
    }

    @Override
    public CompletableFuture<Optional<Backup>> findBackup(final Key world) {
        return CompletableFuture.completedFuture(listBackupFiles(world).findFirst());
    }

    @Override
    public CompletableFuture<Optional<Backup>> findBackup(final Key world, final String name) {
        return CompletableFuture.completedFuture(findBackupNow(world, name));
    }

    private Optional<Backup> findBackupNow(final Key world, final String name) {
        final var path = resolveBackupPath(world, name);
        if (!Files.isRegularFile(path)) return Optional.empty();
        return Optional.of(toBackup(path, world));
    }

    @Override
    public CompletableFuture<Boolean> delete(final Key world, final String name) {
        return delete(world, name, resolveBackupPath(world, name));
    }

    private CompletableFuture<Boolean> delete(final Key world, final String name, final Path path) {
        try {
            return CompletableFuture.completedFuture(Files.deleteIfExists(path));
        } catch (final IOException e) {
            plugin.getComponentLogger().warn("Failed to delete backup {} for world {}", name, world, e);
            return CompletableFuture.completedFuture(false);
        }
    }

    @Override
    public CompletableFuture<Boolean> delete(final Backup backup) {
        if (!(backup instanceof final FileBackup fileBackup))
            throw new IllegalStateException("Tried to delete backup from different provider");
        return delete(backup.key(), backup.name(), fileBackup.path());
    }

    private Path resolveBackupFolder(final Key key) {
        return resolveBackupRoot().resolve(key.namespace()).resolve(key.value());
    }

    private Path resolveBackupRoot() {
        var backupFolder = System.getenv("WORLDS_BACKUP_FOLDER");
        if (backupFolder == null) backupFolder = System.getProperty("worlds.backup.folder");
        if (backupFolder != null) return Path.of(backupFolder);
        final var parent = plugin.getServer().getLevelDirectory().getParent();
        return parent != null ? parent.resolve("backups") : Path.of("backups");
    }

    private Path resolveBackupPath(final Key key, final String name) {
        return resolveBackupFolder(key).resolve(name + ".zip");
    }

    private Backup createBackup(final Path worldDirectory, final Key key, @Nullable final String name) {
        final var folder = resolveBackupFolder(key);
        try {
            Files.createDirectories(folder);
        } catch (final IOException e) {
            throw new WorldOperationException(
                    WorldOperationException.Reason.BACKUP_DIRECTORY_FAILED,
                    e
            ).key(key).path(folder);
        }
        final var timestamp = FORMATTER.format(Instant.now());
        final var fileName = name != null ? name + ".zip" : findAvailableName(folder, timestamp);
        final var backupPath = folder.resolve(fileName);
        if (name != null && Files.isRegularFile(backupPath)) {
            throw new WorldOperationException(WorldOperationException.Reason.BACKUP_NAME_EXISTS).backup(name);
        }
        try {
            final var store = Files.getFileStore(folder);
            final var usable = store.getUsableSpace();
            final var estimated = estimateDirectorySize(worldDirectory);
            // Anvil .mca/.mcc/.dat files are already zlib/LZ4/gzip compressed and shrink by only ~1-5% inside a zip,
            // so require 90% of the raw directory size plus 256 MB headroom to prevent disk-full outages on large worlds
            final var required = (estimated * 9L / 10L) + (256L * 1024L * 1024L);
            if (usable > 0 && usable < required) {
                throw new WorldOperationException(
                        WorldOperationException.Reason.BACKUP_WRITE_FAILED,
                        new IOException("Insufficient disk space for backup: " + usable + " bytes free, need ~" + required)
                ).key(key).path(backupPath);
            }
        } catch (final IOException ignored) {
            // fall through and let the write itself handle filesystem limitations
        }
        try (final var output = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(
                backupPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE
        )))) {
            Files.walkFileTree(worldDirectory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                    if (!file.endsWith("session.lock")) {
                        final var relative = worldDirectory.relativize(file).toString().replace('\\', '/');
                        output.putNextEntry(new ZipEntry(relative));
                        Files.copy(file, output);
                        output.closeEntry();
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (final IOException e) {
            try {
                Files.deleteIfExists(backupPath);
            } catch (final IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            final var backup = name != null ? name : fileName.substring(0, fileName.length() - 4);
            throw new WorldOperationException(
                    WorldOperationException.Reason.BACKUP_WRITE_FAILED, e
            ).key(key).backup(backup).path(backupPath);
        }
        try {
            final var attrs = Files.readAttributes(backupPath, BasicFileAttributes.class);
            final var backupName = backupPath.getFileName().toString();
            return new FileBackup(
                    backupName.substring(0, backupName.length() - 4),
                    attrs.creationTime().toInstant(),
                    attrs.size(),
                    backupPath,
                    key
            );
        } catch (final IOException e) {
            throw new WorldOperationException(
                    WorldOperationException.Reason.BACKUP_READ_FAILED,
                    e
            ).key(key).path(backupPath);
        }
    }

    private void restoreBackup(final Key key, final Path backupFile) throws IOException {
        final var worldDirectory = plugin.resolveLevelDirectory(key);
        Path tempPath;
        do {
            tempPath = worldDirectory.resolveSibling("." + UUID.randomUUID());
        } while (Files.isDirectory(tempPath));
        try (final var input = new ZipInputStream(Files.newInputStream(backupFile, StandardOpenOption.READ))) {
            ZipEntry entry;
            final var root = tempPath.toAbsolutePath().normalize();
            while ((entry = input.getNextEntry()) != null) {
                final Path resolved;
                try {
                    resolved = resolveZipEntry(root, entry);
                } catch (final IOException e) {
                    continue;
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                } else {
                    final var parent = resolved.getParent();
                    if (parent != null) Files.createDirectories(parent);
                    Files.copy(input, resolved);
                }
            }
            deleteRecursively(worldDirectory);
            Files.move(tempPath, worldDirectory, StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            try {
                if (Files.exists(tempPath)) deleteRecursively(tempPath);
            } catch (final IOException ignored) {
            }
            throw e;
        }
    }

    private Stream<Backup> listBackupFiles(final Key key) {
        final var folder = resolveBackupFolder(key);
        if (!Files.isDirectory(folder)) return Stream.empty();
        try (final var files = Files.list(folder)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".zip"))
                    .map(path -> toBackup(path, key))
                    .sorted(Comparator.comparing(Backup::createdAt).reversed())
                    .toList()
                    .stream();
        } catch (final IOException e) {
            plugin.getComponentLogger().warn("Failed to list backups for {}", key, e);
            return Stream.empty();
        }
    }

    private static Backup toBackup(final Path path, final Key key) {
        try {
            final var attributes = Files.readAttributes(path, BasicFileAttributes.class);
            final var fileName = path.getFileName().toString();
            return new FileBackup(
                    fileName.substring(0, fileName.length() - 4),
                    attributes.lastModifiedTime().toInstant(),
                    attributes.size(), path, key
            );
        } catch (final IOException e) {
            final var fileName = path.getFileName().toString();
            return new FileBackup(
                    fileName.substring(0, fileName.length() - 4),
                    Instant.EPOCH, 0, path, key
            );
        }
    }

    private static String findAvailableName(final Path directory, final String baseName) {
        var candidate = baseName + ".zip";
        if (!Files.exists(directory.resolve(candidate))) return candidate;
        for (var i = 1; ; i++) {
            candidate = baseName + "-" + i + ".zip";
            if (!Files.exists(directory.resolve(candidate))) return candidate;
        }
    }

    private static Path resolveZipEntry(final Path root, final ZipEntry entry) throws IOException {
        final var target = root.resolve(entry.getName()).normalize();
        if (!target.startsWith(root)) {
            throw new IOException("Zip entry outside target dir: " + entry.getName());
        }
        return target;
    }

    private static long estimateDirectorySize(final Path root) throws IOException {
        final var total = new java.util.concurrent.atomic.AtomicLong();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                if (!file.endsWith("session.lock")) total.addAndGet(attrs.size());
                return FileVisitResult.CONTINUE;
            }
        });
        return total.get();
    }

    private static void deleteRecursively(final Path path) throws IOException {
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(final Path dir, @Nullable final IOException exc) throws IOException {
                if (exc != null) throw exc;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public record FileBackup(String name, Instant createdAt, long size, Path path, Key key) implements Backup {
        @Override
        public BackupProvider provider() {
            return SimpleBackupProvider.INSTANCE;
        }
    }
}
