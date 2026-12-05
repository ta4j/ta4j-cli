/*
 * SPDX-License-Identifier: MIT
 */
package org.ta4j.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PosixResultAccessTest {

    @TempDir
    Path tempDir;

    private static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    private void assumePosix() {
        assumeTrue(Files.getFileAttributeView(tempDir, PosixFileAttributeView.class) != null);
        assumeTrue(MAC || System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux"));
    }

    private static int mode(Path file) throws IOException {
        return (Integer) Files.getAttribute(file, "unix:mode", LinkOption.NOFOLLOW_LINKS) & 07777;
    }

    private static String run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).withFailMessage("%s", out).isZero();
        return out;
    }

    @Test
    public void replacementKeepsModeAndGroupAndContentIsNew() throws Exception {
        assumePosix();
        Path result = tempDir.resolve("result.json");
        Files.writeString(result, "old");
        Files.setPosixFilePermissions(result, PosixFilePermissions.fromString("rw-r-----"));
        // Move to another group the user belongs to, when there is one.
        Object primary = Files.getAttribute(result, "unix:gid");
        for (String gid : run("/usr/bin/id", "-G").trim().split("\\s+")) {
            if (!Integer.valueOf(gid).equals(primary)) {
                Files.setAttribute(result, "unix:gid", Integer.valueOf(gid));
                break;
            }
        }
        Object group = Files.getAttribute(result, "unix:gid");

        StagedFileWriter.writeString(result, "new");

        assertThat(Files.readString(result)).isEqualTo("new");
        assertThat(mode(result)).isEqualTo(0640);
        assertThat(Files.getAttribute(result, "unix:gid")).isEqualTo(group);
    }

    @Test
    public void replacesOwnerWriteOnlyResultWithoutReadingIt() throws Exception {
        assumePosix();
        Path result = Files.writeString(tempDir.resolve("write-only"), "old");
        Files.setPosixFilePermissions(result, PosixFilePermissions.fromString("-w-------"));
        assumeTrue(!Files.isReadable(result), "requires an unprivileged owner");

        StagedFileWriter.writeString(result, "new");

        assertThat(mode(result)).isEqualTo(0200);
        Files.setPosixFilePermissions(result, PosixFilePermissions.fromString("r--------"));
        assertThat(Files.readString(result)).isEqualTo("new");
    }

    @Test
    public void replacementKeepsAcl() throws Exception {
        assumePosix();
        Path result = tempDir.resolve("result.json");
        Files.writeString(result, "old");
        String entry;
        if (MAC) {
            run("/bin/chmod", "+a", "everyone allow read", result.toString());
            entry = "everyone allow read";
        } else {
            assumeTrue(
                    Files.isExecutable(Path.of("/usr/bin/setfacl")) && Files.isExecutable(Path.of("/usr/bin/getfacl")));
            String user = "12345";
            try {
                run("/usr/bin/setfacl", "-m", "u:" + user + ":r", result.toString());
            } catch (AssertionError unsupported) {
                assumeTrue(false, "filesystem lacks ACLs");
            }
            entry = "user:" + user + ":r";
        }
        Files.setPosixFilePermissions(result, PosixFilePermissions.fromString("rw-r-----"));

        StagedFileWriter.writeString(result, "new");

        String listing = MAC ? run("/bin/ls", "-lde", result.toString())
                : run("/usr/bin/getfacl", "-cn", result.toString());
        assertThat(listing).contains(entry);
        assertThat(mode(result)).isEqualTo(0640);
    }

    @Test
    public void newlineInFileNameCannotInjectAclEntries() throws Exception {
        assumeTrue(MAC);
        assumePosix();
        Path result = tempDir.resolve("daily\nreport");
        Files.writeString(result, "old");
        run("/bin/chmod", "+a", "everyone allow read", result.toString());

        StagedFileWriter.writeString(result, "new");

        String listing = run("/bin/ls", "-ldeb", result.toString());
        assertThat(listing).contains("everyone allow read");
        assertThat(listing.lines().filter(l -> l.matches("^ *\\d+: .*"))).hasSize(1);
        assertThat(Files.readString(result)).isEqualTo("new");
    }

    @Test
    public void replacementRemovesAnAclThatTheDirectoryWouldHaveInherited() throws Exception {
        assumeTrue(MAC);
        assumePosix();
        Path result = tempDir.resolve("result.json");
        Files.writeString(result, "old");
        Path staged = Files.writeString(tempDir.resolve("staged"), "new");
        run("/bin/chmod", "+a", "everyone deny read", staged.toString());

        PosixResultAccess.preserve(result, staged);

        assertThat(run("/bin/ls", "-lde", staged.toString())).doesNotContain("deny");
    }

    @Test
    public void existingFileWithSetuidBitIsRejectedAndLeftUntouched() throws Exception {
        assumePosix();
        Path result = tempDir.resolve("result.json");
        Files.writeString(result, "old");
        run("/bin/chmod", "4755", result.toString());

        assertThatThrownBy(() -> StagedFileWriter.writeString(result, "new")).isInstanceOf(IOException.class);

        assertThat(Files.readString(result)).isEqualTo("old");
        assertThat(mode(result)).isEqualTo(04755);
        try (var names = Files.list(tempDir)) {
            assertThat(names.map(p -> p.getFileName().toString())).containsExactly("result.json");
        }
    }
}
