/*
 * SPDX-License-Identifier: MIT
 */
package org.ta4j.cli;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/**
 * Publishes over an existing Windows result file while keeping its security
 * descriptor, without a window in which report bytes sit under an inherited
 * ACL.
 *
 * <p>
 * {@code Files.move(..., REPLACE_EXISTING)} gives the destination the staged
 * file's inherited ACL, dropping an explicit DACL or its inheritance
 * protection. Instead the caller first {@link #restrict(Path) restricts} the
 * empty staged file to its owner, writes the report, and then calls
 * {@link #replace(Path, Path) replace}. That copies the destination's owner,
 * group and DACL (including the protected flag) onto the staged file where they
 * differ, and swaps the file with one native {@code System.IO.File.Replace}
 * ({@code ReplaceFileW}, {@code ignoreMetadataErrors} false) through the
 * built-in Windows PowerShell. All security changes happen before publication;
 * nothing is rolled back afterwards. The SACL is not carried over, which needs
 * {@code SeSecurityPrivilege}. New outputs keep the inherited ACL and do not
 * use this class. Paths travel in environment variables and the script in
 * {@code -EncodedCommand}, so no path is parsed as script text.
 *
 * @since 1.0.0
 */
final class WindowsResultPublication {

    private static final long TIMEOUT_SECONDS = 60;
    private static final String ACCESS_DENIED_PREFIX = "UnauthorizedAccessException:";

    private static final String PRELUDE = """
            $ErrorActionPreference = 'Stop'
            try {
              $sid = [System.Security.Principal.SecurityIdentifier]
              $all = [System.Security.AccessControl.AccessControlSections]'Owner,Group,Access'
              $staged = $env:TA4J_CLI_STAGED
            """;

    private static final String EPILOGUE = """
            } catch {
              [Console]::Error.WriteLine($_.Exception.GetType().Name + ': ' + $_.Exception.Message)
              exit 1
            }
            """;

    private static final String RESTRICT = PRELUDE + """
              $owner = [System.IO.File]::GetAccessControl($staged, 'Owner').GetOwner($sid)
              $acl = New-Object System.Security.AccessControl.FileSecurity
              $acl.SetAccessRuleProtection($true, $false)
              $rule = New-Object System.Security.AccessControl.FileSystemAccessRule($owner, 'FullControl', 'Allow')
              $acl.AddAccessRule($rule)
              [System.IO.File]::SetAccessControl($staged, $acl)
            """ + EPILOGUE;

    private static final String REPLACE = PRELUDE
            + """
                      $existing = $env:TA4J_CLI_EXISTING
                      $want = [System.IO.File]::GetAccessControl($existing, $all)
                      $cur = [System.IO.File]::GetAccessControl($staged, $all)
                      $none = [System.Security.AccessControl.AccessControlSections]::None
                      $sections = $none
                      if ($cur.GetSecurityDescriptorSddlForm('Access') -ne $want.GetSecurityDescriptorSddlForm('Access')) {
                        $sections = $sections -bor [System.Security.AccessControl.AccessControlSections]::Access
                      }
                      if ("$($cur.GetOwner($sid))" -ne "$($want.GetOwner($sid))") {
                        $sections = $sections -bor [System.Security.AccessControl.AccessControlSections]::Owner
                      }
                      if ("$($cur.GetGroup($sid))" -ne "$($want.GetGroup($sid))") {
                        $sections = $sections -bor [System.Security.AccessControl.AccessControlSections]::Group
                      }
                      if ($sections -ne $none) {
                        $sd = New-Object System.Security.AccessControl.FileSecurity
                        $sd.SetSecurityDescriptorSddlForm($want.GetSecurityDescriptorSddlForm($all), $sections)
                        [System.IO.File]::SetAccessControl($staged, $sd)
                      }
                      [System.IO.File]::Replace($staged, $existing, [System.Management.Automation.Language.NullString]::Value, $false)
                    """
            + EPILOGUE;

    private WindowsResultPublication() {
    }

    /**
     * Restricts the empty staged file to a protected DACL that grants only its
     * owner full control, so the report is never written under the parent's
     * inherited ACL. The owner can still delete the file.
     *
     * @param staged newly created, still empty staged file
     * @throws IOException when the DACL cannot be applied
     */
    static void restrict(Path staged) throws IOException {
        run(RESTRICT, null, staged);
    }

    /**
     * Atomically replaces {@code existing} with {@code staged}, preserving the
     * existing file's owner, group and DACL. The staged file is consumed on success
     * and left in place on failure, in which case the previous bytes remain.
     *
     * @param existing existing regular file on the default Windows filesystem
     * @param staged   fully written file on the same volume
     * @throws IOException when the descriptor cannot be preserved or the
     *                     replacement fails
     */
    static void replace(Path existing, Path staged) throws IOException {
        run(REPLACE, existing, staged);
    }

    private static void run(String script, Path existing, Path staged) throws IOException {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null || systemRoot.isBlank()) {
            throw new IOException("SystemRoot is not set; cannot locate Windows PowerShell");
        }
        Path powershell = Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        if (!Files.isRegularFile(powershell)) {
            throw new IOException("Windows PowerShell not found at " + powershell);
        }
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        Path log = Files.createTempFile("ta4j-cli-acl", ".log");
        try {
            ProcessBuilder builder = new ProcessBuilder(powershell.toString(), "-NoLogo", "-NoProfile",
                    "-NonInteractive", "-OutputFormat", "Text", "-EncodedCommand", encoded);
            if (existing != null) {
                builder.environment().put("TA4J_CLI_EXISTING", existing.toAbsolutePath().toString());
            }
            builder.environment().put("TA4J_CLI_STAGED", staged.toAbsolutePath().toString());
            builder.redirectInput(ProcessBuilder.Redirect.from(new File("NUL")));
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            builder.redirectError(log.toFile());
            Process process = builder.start();
            int exit;
            try {
                if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly().waitFor();
                    throw new IOException("Timed out applying access controls to " + staged);
                }
                exit = process.exitValue();
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted applying access controls to " + staged, e);
            }
            if (exit != 0) {
                String message = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).strip();
                if (message.startsWith(ACCESS_DENIED_PREFIX)) {
                    throw new AccessDeniedException(staged.toString(), existing == null ? null : existing.toString(),
                            message);
                }
                throw new IOException("Cannot preserve access controls for " + (existing == null ? staged : existing)
                        + ": " + (message.isEmpty() ? "exit " + exit : message));
            }
        } finally {
            Files.deleteIfExists(log);
        }
    }
}
