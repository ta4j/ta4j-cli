/*
 * SPDX-License-Identifier: MIT
 */
package org.ta4j.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledOnOs(OS.WINDOWS)
class WindowsResultPublicationTest {

    @TempDir
    Path tempDir;

    @Test
    public void restrictedStagingIgnoresAPermissiveParentAndCanStillBeWrittenAndRemoved() throws Exception {
        icacls(tempDir, "/grant", "*S-1-1-0:(OI)(CI)(F)");
        Path staged = Files.createFile(tempDir.resolve("result.json.partial"));
        assertThat(entries(staged).size()).isGreaterThan(1);

        WindowsResultPublication.restrict(staged);

        assertThat(entries(staged)).singleElement().satisfies(entry -> {
            assertThat(entry.type()).isEqualTo(AclEntryType.ALLOW);
            assertThat(entry.principal()).isEqualTo(owner(staged));
        });
        Files.writeString(staged, "report");
        Files.delete(staged);
    }

    @Test
    public void replacementKeepsAnExplicitProtectedDaclOfTheExistingFile() throws Exception {
        Path existing = tempDir.resolve("result [1] $x.json");
        Path staged = Files.createFile(tempDir.resolve("result [1] $x.json.partial"));
        Files.writeString(existing, "old");
        icacls(existing, "/inheritance:r");
        icacls(existing, "/grant:r", owner(existing).getName() + ":(F)", "/grant", "*S-1-1-0:(R)");
        String expected = acl(existing);
        WindowsResultPublication.restrict(staged);
        Files.writeString(staged, "new");
        assertThat(acl(staged)).isNotEqualTo(expected);

        WindowsResultPublication.replace(existing, staged);

        assertThat(Files.readString(existing)).isEqualTo("new");
        assertThat(Files.exists(staged)).isFalse();
        assertThat(acl(existing)).isEqualTo(expected);
    }

    private static UserPrincipal owner(Path file) throws IOException {
        return Files.getOwner(file);
    }

    private static List<AclEntry> entries(Path file) throws IOException {
        return Files.getFileAttributeView(file, AclFileAttributeView.class).getAcl();
    }

    private static String acl(Path file) throws IOException, InterruptedException {
        return icacls(file).replace(file.toString(), "").strip();
    }

    private static String icacls(Path file, String... arguments) throws IOException, InterruptedException {
        String[] command = new String[arguments.length + 2];
        command[0] = "icacls";
        command[1] = file.toString();
        System.arraycopy(arguments, 0, command, 2, arguments.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), Charset.defaultCharset());
        assertThat(process.waitFor()).as(output).isZero();
        return output;
    }
}
