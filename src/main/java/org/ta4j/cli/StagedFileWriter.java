/*
 * SPDX-License-Identifier: MIT
 */
package org.ta4j.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

/**
 * Publishes regular-file results by writing a private sibling temporary file
 * and atomically renaming it. Symbolic links are followed. Devices and pipes
 * retain their streaming semantics. If the filesystem cannot atomically publish
 * a regular file, the write fails rather than falling back to copying. A
 * process killed before cleanup may leave a {@code .ta4j-cli-*.partial}
 * sibling; it is never a published result.
 *
 * @since 1.0.0
 */
public final class StagedFileWriter {

    /**
     * Fills the staged file.
     *
     * @since 1.0.0
     */
    @FunctionalInterface
    interface Body {
        /**
         * Writes the complete content to {@code file}.
         *
         * @param file file to fill
         * @throws IOException when the content cannot be written
         */
        void write(Path file) throws IOException;
    }

    private StagedFileWriter() {
    }

    /**
     * Writes UTF-8 text to {@code target}.
     *
     * @param target  result file
     * @param content text to write
     * @throws IOException when the file cannot be written
     * @since 1.0.0
     */
    public static void writeString(Path target, String content) throws IOException {
        write(target, file -> Files.writeString(file, content, StandardCharsets.UTF_8));
    }

    /**
     * Writes {@code target} via {@code body}.
     *
     * @param target result file
     * @param body   fills the staged file
     * @throws IOException when the file cannot be written
     * @since 1.0.0
     */
    static void write(Path target, Body body) throws IOException {
        Path destination = CliSupport.resolveAliasedTarget(target);
        if (Files.exists(destination)) {
            if (!Files.isWritable(destination)) {
                throw new AccessDeniedException(destination.toString());
            }
            if (!Files.isRegularFile(destination)) {
                body.write(destination);
                return;
            }
        }
        Path staged = Files.createTempFile(destination.resolveSibling("."), ".ta4j-cli-", ".partial");
        try {
            body.write(staged);
            copyPermissions(destination, staged);
            Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(staged);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void copyPermissions(Path destination, Path staged) throws IOException {
        if (!Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(destination);
            Files.setPosixFilePermissions(staged, permissions);
        } catch (UnsupportedOperationException nonPosix) {
            // Non-POSIX file systems keep their default permissions.
        }
    }
}
