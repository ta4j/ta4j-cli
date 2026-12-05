/*
 * SPDX-License-Identifier: MIT
 */
package org.ta4j.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class StagedFileWriterTest {

    @TempDir
    Path tempDir;

    @Test
    public void newPosixResultUsesNormalCreationPermissions() throws Exception {
        assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"));
        Path reference = Files.createFile(tempDir.resolve("ordinary"));
        Path output = tempDir.resolve("result.json");

        StagedFileWriter.writeString(output, "complete");

        assertThat(Files.getPosixFilePermissions(output)).isEqualTo(Files.getPosixFilePermissions(reference));
        assertThat(Files.readString(output)).isEqualTo("complete");
    }

    @Test
    public void failureWhileWritingKeepsPreviousBytesAndRemovesThePartialFile() throws Exception {
        Path target = tempDir.resolve("result.json");
        Files.writeString(target, "previous");

        assertThatThrownBy(() -> StagedFileWriter.write(target, staged -> {
            Files.writeString(staged, "half-writ");
            throw new IOException("disk full");
        })).isInstanceOf(IOException.class).hasMessage("disk full");

        assertThat(Files.readString(target)).isEqualTo("previous");
        assertThat(names(tempDir)).containsExactly("result.json");
    }

    @Test
    public void failureWhileWritingANewFileLeavesNothingBehind() {
        Path target = tempDir.resolve("new.json");

        assertThatThrownBy(() -> StagedFileWriter.write(target, staged -> {
            Files.writeString(staged, "half-writ");
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(names(tempDir)).isEmpty();
    }

    @Test
    public void replacesAnExistingRegularFile() throws Exception {
        Path target = tempDir.resolve("result.json");
        Files.writeString(target, "previous bytes that are longer");

        StagedFileWriter.writeString(target, "next");

        assertThat(Files.readString(target)).isEqualTo("next");
        assertThat(names(tempDir)).containsExactly("result.json");
    }

    @Test
    public void replacesTheTargetOfASymbolicLinkAndKeepsTheLink() throws Exception {
        Path real = tempDir.resolve("real.json");
        Path link = tempDir.resolve("link.json");
        Files.writeString(real, "previous");
        try {
            Files.createSymbolicLink(link, real.getFileName());
        } catch (UnsupportedOperationException | IOException unavailable) {
            assumeTrue(false, "symbolic links unavailable");
        }

        StagedFileWriter.writeString(link, "next");

        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readString(real, StandardCharsets.UTF_8)).isEqualTo("next");
        Files.delete(real);
        assertThatThrownBy(() -> StagedFileWriter.write(link, staged -> {
            Files.writeString(staged, "incomplete");
            throw new IOException("cancelled");
        })).isInstanceOf(IOException.class);
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(real).doesNotExist();
        StagedFileWriter.writeString(link, "restored");
        assertThat(Files.readString(real)).isEqualTo("restored");
        assertThat(names(tempDir)).containsExactlyInAnyOrder("real.json", "link.json");
    }

    @Test
    public void missingResultThroughLinkAndParentMatchesFilesystemResolution() throws Exception {
        Path nested = Files.createDirectories(tempDir.resolve("reports/nested"));
        Path directoryLink = Files.createSymbolicLink(tempDir.resolve("directory"), nested);
        Path relative = directoryLink.getFileName().resolve("../daily.json");
        Path link = Files.createSymbolicLink(tempDir.resolve("latest"), relative);
        Files.writeString(link, "ordinary");
        Path expected = link.toRealPath();
        Files.delete(expected);

        assertThat(CliSupport.sameFile(link, expected)).isTrue();
        StagedFileWriter.writeString(link, "staged");

        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readString(expected)).isEqualTo("staged");
    }

    @Test
    public void existingDirectoriesAreNotReplacedAndTheWriteErrorSurfaces() throws Exception {
        Path directory = Files.createDirectories(tempDir.resolve("a-directory"));

        assertThatThrownBy(() -> StagedFileWriter.writeString(directory, "x")).isInstanceOf(IOException.class);

        assertThat(directory).isDirectory();
        assertThat(names(tempDir)).containsExactly("a-directory");
    }

    private static List<String> names(Path directory) {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.map(path -> path.getFileName().toString()).toList();
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
