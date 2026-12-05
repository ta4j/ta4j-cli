/*
 * SPDX-License-Identifier: MIT
 */
package org.ta4j.cli;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;

/**
 * Publishes regular-file results by staging a complete file on the same
 * filesystem and atomically replacing the destination. Symbolic links are
 * followed. Devices and pipes retain their streaming semantics. If the
 * filesystem cannot atomically publish a regular file, the write fails rather
 * than falling back to copying. A process killed before cleanup may leave a
 * {@code .ta4j-cli-*} staging entry beside the destination; it is never a
 * published result.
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
        if (Files.exists(target)) {
            if (!Files.isWritable(target)) {
                throw new AccessDeniedException(target.toString());
            }
            if (!Files.isRegularFile(target)) {
                body.write(target);
                return;
            }
        }
        Path destination = CliSupport.resolveAliasedTarget(target);
        Path parent = destination.resolveSibling(".");
        boolean posix = Files.getFileStore(parent).supportsFileAttributeView(PosixFileAttributeView.class);
        Path directory = posix ? Files.createTempDirectory(parent, ".ta4j-cli-") : null;
        try (Closeable removeDirectory = () -> {
            if (directory != null) {
                Files.delete(directory);
            }
        }) {
            Path staged = posix ? Files.createFile(directory.resolve("result.partial"))
                    : Files.createTempFile(parent, ".ta4j-cli-", ".partial");
            try (Closeable removeStaged = () -> Files.deleteIfExists(staged)) {
                if (directory != null) {
                    PosixResultAccess.restrictDirectory(directory);
                } else if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
                    WindowsResultPublication.restrict(staged);
                }
                body.write(staged);
                if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) {
                    if (!posix) {
                        WindowsResultPublication.replace(destination, staged);
                        return;
                    }
                    PosixResultAccess.preserve(destination, staged);
                }
                Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
