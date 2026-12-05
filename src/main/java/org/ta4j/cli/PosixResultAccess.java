/*
 * SPDX-License-Identifier: MIT
 */
package org.ta4j.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Copies the access-control state of an existing POSIX regular file onto a
 * staged replacement before it is atomically renamed over the original. Owner,
 * group, permission bits and extended ACLs are carried over using the platform
 * tools; the file content is never read or copied. Setuid, setgid and sticky
 * bits, file capabilities and other extended attributes are never transferred.
 *
 * <p>
 * Supported platforms are Linux (ACL-aware GNU coreutils; {@code getfacl} and
 * {@code setfacl} for unreadable files with extended ACLs) and macOS
 * ({@code ls -e} and {@code chmod -E/-N}). An unsupported platform, special
 * mode bits, or insufficient privilege cause an {@link IOException} before
 * publication.
 *
 * @since 1.0.0
 */
final class PosixResultAccess {

    private static final int SPECIAL_BITS = 07000;
    // "ls -b" escapes control characters, so a file name can never produce an extra
    // line.
    private static final Pattern ACL_ENTRY = Pattern.compile("^ *\\d+: ((?:user|group):\\S.* (?:allow|deny) .+)$");
    private static final long TOOL_TIMEOUT_SECONDS = 30;

    private PosixResultAccess() {
    }

    /**
     * Removes inherited macOS directory ACLs that could allow access despite the
     * staging directory's owner-only mode. Apply after creating the empty result
     * file so it can inherit its normal creation attributes.
     *
     * @param directory private staging directory
     * @throws IOException if the directory cannot be secured
     */
    static void restrictDirectory(Path directory) throws IOException {
        if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac")) {
            run(null, "/bin/chmod", "-N", directory.toString());
        }
    }

    /**
     * Makes {@code staged} carry the owner, group, mode and ACL of
     * {@code existing}.
     *
     * @param existing existing regular file that will be replaced
     * @param staged   freshly created staged file in the same filesystem
     * @throws IOException if the platform is unsupported, the existing file has
     *                     setuid/setgid/sticky bits, or any attribute cannot be
     *                     preserved
     */
    static void preserve(Path existing, Path staged) throws IOException {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        boolean mac = os.contains("mac");
        if (!mac && !os.contains("linux")) {
            throw new IOException("Cannot preserve access controls on unsupported OS: " + os);
        }
        PosixFileAttributeView view = Files.getFileAttributeView(existing, PosixFileAttributeView.class);
        PosixFileAttributeView target = Files.getFileAttributeView(staged, PosixFileAttributeView.class);
        if (view == null || target == null) {
            throw new IOException("Filesystem does not expose POSIX attributes: " + existing);
        }
        int mode = (Integer) Files.getAttribute(existing, "unix:mode", LinkOption.NOFOLLOW_LINKS);
        if ((mode & SPECIAL_BITS) != 0) {
            throw new IOException("Refusing to replace file with setuid/setgid/sticky bits: " + existing);
        }
        PosixFileAttributes before = view.readAttributes();
        PosixFileAttributes current = target.readAttributes();
        // Owner/group first: chown clears setuid/setgid, and mode is applied
        // afterwards.
        UserPrincipal owner = before.owner();
        if (!owner.equals(current.owner())) {
            target.setOwner(owner);
        }
        GroupPrincipal group = before.group();
        if (!group.equals(current.group())) {
            target.setGroup(group);
        }
        if (mac) {
            copyMacAcl(existing, staged);
            Files.setPosixFilePermissions(staged, before.permissions());
        } else if (Files.isReadable(existing)) {
            run(null, "/bin/cp", "--attributes-only", "--preserve=mode", "--", existing.toString(), staged.toString());
        } else {
            copyWriteOnlyAccess(existing, staged, before);
        }
        verify(existing, staged, mode);
    }

    private static void copyWriteOnlyAccess(Path existing, Path staged, PosixFileAttributes before) throws IOException {
        String listing = new String(
                run(null, "/bin/ls", "-ldn", "--quoting-style=escape", "--", existing.toString(), staged.toString()),
                StandardCharsets.UTF_8);
        List<String> entries = listing.lines().toList();
        if (entries.size() == 2 && entries.stream().allMatch(line -> line.matches("^-.{9}[ .].*"))) {
            Files.setPosixFilePermissions(staged, before.permissions());
        } else {
            byte[] acl = run(null, "/usr/bin/getfacl", "-cpn", "--", existing.toString());
            run(acl, "/usr/bin/setfacl", "--no-mask", "--set-file=-", "--", staged.toString());
        }
    }

    private static void copyMacAcl(Path existing, Path staged) throws IOException {
        byte[] listing = run(null, "/bin/ls", "-ldeb", existing.toString());
        List<String> aces = new ArrayList<>();
        String[] lines = new String(listing, StandardCharsets.UTF_8).split("\n");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            Matcher ace = ACL_ENTRY.matcher(line);
            if (!ace.matches()) {
                throw new IOException("Unparseable ACL entry for " + existing + ": " + line);
            }
            aces.add(ace.group(1));
        }
        // -N clears any ACL inherited from the directory; -E then installs the
        // original.
        run(null, "/bin/chmod", "-N", staged.toString());
        if (!aces.isEmpty()) {
            byte[] input = (String.join("\n", aces) + "\n").getBytes(StandardCharsets.UTF_8);
            run(input, "/bin/chmod", "-E", staged.toString());
        }
    }

    private static void verify(Path existing, Path staged, int expectedMode) throws IOException {
        for (String attribute : new String[] { "unix:uid", "unix:gid" }) {
            if (!Files.getAttribute(existing, attribute).equals(Files.getAttribute(staged, attribute))) {
                throw new IOException("Could not preserve " + attribute + " on " + staged);
            }
        }
        int actual = (Integer) Files.getAttribute(staged, "unix:mode", LinkOption.NOFOLLOW_LINKS);
        if (((actual ^ expectedMode) & 07777) != 0) {
            throw new IOException("Could not preserve mode on " + staged);
        }
    }

    private static byte[] run(byte[] stdin, String... command) throws IOException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[][] output = new byte[1][];
        Thread reader = Thread.ofVirtual().start(() -> {
            try (InputStream in = process.getInputStream()) {
                output[0] = in.readAllBytes();
            } catch (IOException unreadable) {
                // A missing result fails closed below; partial ACL output must never be used.
            }
        });
        try {
            try (OutputStream out = process.getOutputStream()) {
                if (stdin != null) {
                    out.write(stdin);
                }
            }
            if (!process.waitFor(TOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IOException(command[0] + " timed out");
            }
            reader.join();
            byte[] bytes = output[0];
            if (bytes == null) {
                throw new IOException("Could not read metadata tool output: " + command[0]);
            }
            if (process.exitValue() != 0) {
                throw new IOException(command[0] + " failed (" + process.exitValue() + "): "
                        + new String(bytes, StandardCharsets.UTF_8).strip());
            }
            return bytes;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(command[0] + " interrupted", e);
        } finally {
            process.destroyForcibly();
        }
    }
}
