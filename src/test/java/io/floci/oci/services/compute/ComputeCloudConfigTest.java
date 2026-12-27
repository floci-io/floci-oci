package io.floci.oci.services.compute;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ComputeCloudConfigTest {

    private static final String CONFIG = String.join("\n",
            "#cloud-config",
            "bootcmd:",
            "  - echo boot > /tmp/boot",
            "groups:",
            "  - admins",
            "  - ops: [opc]",
            "users:",
            "  - default",
            "  - name: app",
            "    gecos: App User",
            "    shell: /bin/bash",
            "    groups: admins, wheel",
            "    sudo: ALL=(ALL) NOPASSWD:ALL",
            "    ssh_authorized_keys:",
            "      - ssh-ed25519 AAAA app",
            "ssh_authorized_keys:",
            "  - ssh-ed25519 AAAA extra",
            "write_files:",
            "  - path: /etc/app/config.ini",
            "    content: |",
            "      name='quoted'",
            "    permissions: '0600'",
            "    owner: app:app",
            "  - path: /etc/app/blob",
            "    encoding: b64",
            "    content: aGVsbG8=",
            "  - path: /etc/app/late",
            "    content: late",
            "    defer: true",
            "  - path: /etc/app/zipped",
            "    encoding: gz+b64",
            "    content: H4sI",
            "timezone: Europe/Madrid",
            "package_update: true",
            "packages:",
            "  - git",
            "  - [nginx, 1.20.1]",
            "runcmd:",
            "  - echo \"it's done\" > /tmp/done",
            "  - [touch, /tmp/argv]",
            "hostname: web1",
            "final_message: all set",
            "");

    private static String script() {
        return ComputeCloudConfig.toScript(CONFIG, "opc").text();
    }

    @Test
    void theScriptIsValidShell() throws Exception {
        Process check = new ProcessBuilder("sh", "-n").redirectErrorStream(true).start();
        try (OutputStream in = check.getOutputStream()) {
            in.write(script().getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(check.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, check.exitValue(), new String(check.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void anEmptyCommandListIsSkippedAndTheScriptsStayValidShell() throws Exception {
        String config = "#cloud-config\nbootcmd:\n  - []\n  - [echo, next]\nruncmd:\n  - []\n  - echo last\n";
        ComputeCloudConfig.Script everyBoot = ComputeCloudConfig.everyBoot(ComputeCloudConfig.parse(config), List.of(),
                List.of());

        for (String script : List.of(ComputeCloudConfig.toScript(config, "opc").text(), everyBoot.text())) {
            assertTrue(script.contains("'echo' 'next' ||"), script);
            Process check = new ProcessBuilder("sh", "-n").redirectErrorStream(true).start();
            try (OutputStream in = check.getOutputStream()) {
                in.write(script.getBytes(StandardCharsets.UTF_8));
            }
            assertTrue(check.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, check.exitValue(), new String(check.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void modulesRunInCloudInitOrder() {
        String script = script();
        int boot = script.indexOf("echo boot > /tmp/boot");
        int file = script.indexOf("/etc/app/config.ini");
        int users = script.indexOf("useradd -m -s '/bin/bash' -c 'App User' 'app'");
        int packages = script.indexOf("dnf install -y 'git' 'nginx-1.20.1'");
        int deferred = script.indexOf("/etc/app/late");
        int runcmd = script.indexOf("it'\\''s done");
        assertTrue(script.startsWith("#!/bin/sh\n"));
        assertTrue(boot > 0 && boot < file && file < users && users < packages && packages < deferred
                && deferred < runcmd, script);
        assertTrue(script.contains("apt-get install -y -q 'git' 'nginx=1.20.1'"));
        assertTrue(script.contains("dnf makecache -y"));
        assertTrue(script.contains("'touch' '/tmp/argv'"));
        assertTrue(script.endsWith("echo 'floci-oci: #cloud-config applied'\n"));
    }

    @Test
    void usersGroupsAndKeysAreCreated() {
        String script = script();
        assertTrue(script.contains("getent group 'admins' >/dev/null || groupadd 'admins'"));
        assertTrue(script.contains("usermod -aG 'ops' 'opc'"));
        assertTrue(script.contains("usermod -aG 'wheel' 'app'"));
        assertTrue(script.contains("printf '%s %s\\n' 'app' 'ALL=(ALL) NOPASSWD:ALL' >> /etc/sudoers.d/90-cloud-init-users"));
        assertTrue(script.contains("printf '%s\\n' 'ssh-ed25519 AAAA app'"));
        assertTrue(script.contains("home=$(getent passwd 'opc' | cut -d: -f6)"), "top-level keys go to the default user");
        assertTrue(script.contains("printf '%s\\n' 'ssh-ed25519 AAAA extra'"));
    }

    @Test
    void filesAreWrittenFromBase64WithTheirModeAndOwner() {
        String script = script();
        assertTrue(script.contains("printf '%s' 'bmFtZT0ncXVvdGVkJwo=' | base64 -d > '/etc/app/config.ini'"), script);
        assertTrue(script.contains("chmod '0600' '/etc/app/config.ini'"));
        assertTrue(script.contains("chown 'app:app' '/etc/app/config.ini'"));
        assertTrue(script.contains("printf '%s' 'aGVsbG8=' | base64 -d > '/etc/app/blob'"));
        assertTrue(script.contains("write_files encoding gz+b64 of /etc/app/zipped is not supported"));
        assertTrue(script.contains("ln -sf /usr/share/zoneinfo/Europe/Madrid /etc/localtime"));
    }

    @Test
    void unsupportedKeysAreNamed() {
        ComputeCloudConfig.Script script = ComputeCloudConfig.toScript(CONFIG, "opc");
        assertEquals(List.of("hostname"), script.ignored());
        assertTrue(script.text().contains("#cloud-config keys not applied: hostname"));
        assertTrue(script.text().contains("echo 'all set'"));
    }

    /** Runs a generated script with {@code sh} and returns its output. */
    private static String run(String script) throws Exception {
        Process process = new ProcessBuilder("sh").redirectErrorStream(true).start();
        try (OutputStream in = process.getOutputStream()) {
            in.write(script.getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    @Test
    void aFailedCommandReportsItsExitCode() throws Exception {
        String output = run(ComputeCloudConfig.toScript(
                "#cloud-config\nruncmd:\n  - [sh, -c, 'exit 3']\n  - echo after\n", "opc").text());

        assertTrue(output.contains("floci-oci: runcmd command failed with exit 3"), output);
        assertTrue(output.contains("after"), "the next command still runs: " + output);
    }

    @Test
    void aModuleStopsAtItsFirstFailingStepAndReportsIt(@TempDir Path dir) throws Exception {
        Path broken = dir.resolve("broken");
        Path next = dir.resolve("next");
        String config = String.join("\n",
                "#cloud-config",
                "write_files:",
                "  - path: " + broken,
                "    encoding: b64",
                "    content: '@@@ not base64 @@@'",
                "  - path: " + next,
                "    content: written",
                "");

        String output = run(ComputeCloudConfig.toScript(config, "opc").text());

        assertTrue(output.contains("floci-oci: cloud-config write_files " + broken + " failed"),
                "a failing step before the last one is reported: " + output);
        assertEquals("written", Files.readString(next), "the next module still runs");
    }

    @Test
    void unreadableConfigIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> ComputeCloudConfig.toScript("#cloud-config\n- a\n- b\n", "opc"));
        assertThrows(IllegalArgumentException.class, () -> ComputeCloudConfig.toScript("#cloud-config\nkey: [unclosed\n", "opc"));
        assertEquals(List.of(), ComputeCloudConfig.toScript("#cloud-config\n", "opc").ignored());
    }

    @Test
    void aModuleOfTheWrongShapeIsLeftOutAndTheOthersStillApply(@TempDir Path dir) throws Exception {
        Path written = dir.resolve("written");
        ComputeCloudConfig.Script script = ComputeCloudConfig.toScript(String.join("\n",
                "#cloud-config",
                "runcmd: {a: b}",
                "write_files:",
                "  - path: " + written,
                "    content: still",
                ""), "opc");

        assertEquals(List.of("runcmd (#cloud-config runcmd must be a list)"), script.ignored());
        String output = run(script.text());
        assertTrue(output.contains("floci-oci: #cloud-config runcmd must be a list; runcmd was not applied"), output);
        assertEquals("still", Files.readString(written));
    }

    @Test
    void writeFilesOfTheWrongShapeIsReportedOnceAndTheOthersStillApply(@TempDir Path dir) throws Exception {
        Path written = dir.resolve("written");
        ComputeCloudConfig.Script script = ComputeCloudConfig.toScript(String.join("\n",
                "#cloud-config",
                "write_files: {path: /etc/app.conf}",
                "runcmd:",
                "  - printf still > " + written,
                ""), "opc");

        assertEquals(List.of("write_files (#cloud-config write_files must be a list)"), script.ignored());
        String output = run(script.text());
        String notApplied = "floci-oci: #cloud-config write_files must be a list; write_files was not applied";
        assertEquals(output.indexOf(notApplied), output.lastIndexOf(notApplied), output);
        assertTrue(output.contains(notApplied), output);
        assertEquals("still", Files.readString(written));
    }

    @Test
    void mergeLetsALaterPartReplaceATopLevelKeyWhole() {
        Map<String, Object> merged = ComputeCloudConfig.merge(List.of(
                ComputeCloudConfig.parse("runcmd: [a]\nfinal_message: one\napt: {sources: {x: 1}, proxy: p}\n"),
                ComputeCloudConfig.parse("runcmd: [b]\napt: {sources: {y: 2}}\npackages: [git]\n")));

        assertEquals(List.of("b"), merged.get("runcmd"));
        assertEquals("one", merged.get("final_message"));
        assertEquals(Map.of("sources", Map.of("y", 2)), merged.get("apt"),
                "dict(replace) takes the later mapping whole, as cloud-init's default part merger does");
        assertEquals(List.of("git"), merged.get("packages"));
        assertEquals(Map.of(), ComputeCloudConfig.merge(List.of()));
    }

    @Test
    void aMultipartScriptRunsBoothooksThenModulesThenPartsThenRuncmd() {
        Map<String, Object> config = ComputeCloudConfig.parse(String.join("\n",
                "write_files:",
                "  - path: /etc/early",
                "    content: early",
                "  - path: /etc/late",
                "    content: late",
                "    defer: true",
                "runcmd:",
                "  - echo runcmd",
                "final_message: done",
                ""));
        ComputeUserData.Part boothook = new ComputeUserData.Part("text/cloud-boothook", "part-001",
                "#!/bin/sh\necho boothook\n".getBytes(StandardCharsets.UTF_8));
        ComputeUserData.Part shell = new ComputeUserData.Part("text/x-shellscript", "setup.sh",
                "#!/bin/sh\necho shell\n".getBytes(StandardCharsets.UTF_8));

        String script = ComputeCloudConfig.toScript(config, List.of(boothook), List.of(shell), "opc").text();

        int hook = script.indexOf("/var/lib/cloud/instance/boothooks/part-001");
        int early = script.indexOf("/etc/early");
        int late = script.indexOf("/etc/late");
        int part = script.indexOf("/var/lib/cloud/instance/scripts/setup.sh");
        int runcmd = script.indexOf("sh -c 'echo runcmd'");
        assertTrue(hook > 0 && hook < early && early < late && late < part && part < runcmd, script);
        assertTrue(script.indexOf("echo 'done'") > runcmd);
        assertTrue(script.contains("chmod 700 '/var/lib/cloud/instance/scripts/setup.sh'"));
        assertTrue(script.endsWith("echo 'floci-oci: multipart user_data applied'\n"));
    }

    @Test
    void theWrapperOutputIsTheSameAsTheOverloadWithNoParts() {
        assertEquals(ComputeCloudConfig.toScript(CONFIG, "opc").text(),
                ComputeCloudConfig.toScript(ComputeCloudConfig.parse(CONFIG), List.of(), List.of(), "opc").text());
        assertTrue(script().contains("echo 'floci-oci: applying #cloud-config'"));
    }

    @Test
    void aFailingPartIsReportedAndTheNextPartStillRuns(@TempDir Path dir) throws Exception {
        Path marker = dir.resolve("marker");
        ComputeUserData.Part failing = new ComputeUserData.Part("text/x-shellscript", "part-001",
                "#!/bin/sh\nexit 7\n".getBytes(StandardCharsets.UTF_8));
        ComputeUserData.Part next = new ComputeUserData.Part("text/x-shellscript", "part-002",
                ("echo ran > " + marker + "\n").getBytes(StandardCharsets.UTF_8));
        String script = ComputeCloudConfig.toScript(Map.of(), List.of(), List.of(failing, next), "opc").text()
                .replace("/var/lib/cloud/instance/scripts", dir.toString());

        String output = run(script);

        assertTrue(output.contains("floci-oci: user_data part part-001 failed with exit 7"), output);
        assertEquals("ran\n", Files.readString(marker), "a part without #! runs with sh: " + output);
    }

    @Test
    void aPartReplacesASymbolicLinkAtItsPathInsteadOfWritingThroughIt(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("target");
        Files.writeString(target, "keep");
        Path scripts = Files.createDirectory(dir.resolve("scripts"));
        Files.createSymbolicLink(scripts.resolve("part-001"), target);
        Path marker = dir.resolve("marker");
        ComputeUserData.Part part = new ComputeUserData.Part("text/x-shellscript", "part-001",
                ("#!/bin/sh\necho ran > " + marker + "\n").getBytes(StandardCharsets.UTF_8));
        String script = ComputeCloudConfig.toScript(Map.of(), List.of(), List.of(part), "opc").text()
                .replace("/var/lib/cloud/instance/scripts", scripts.toString());

        String output = run(script);

        assertEquals("keep", Files.readString(target), output);
        assertFalse(Files.isSymbolicLink(scripts.resolve("part-001")), output);
        assertEquals("ran\n", Files.readString(marker), output);
    }

    @Test
    void aPartThatCannotBeWrittenDoesNotRun(@TempDir Path dir) throws Exception {
        Path scripts = Files.createDirectory(dir.resolve("scripts"));
        Files.createDirectory(scripts.resolve("part-001"));
        Path marker = dir.resolve("marker");
        ComputeUserData.Part part = new ComputeUserData.Part("text/x-shellscript", "part-001",
                ("#!/bin/sh\necho ran > " + marker + "\n").getBytes(StandardCharsets.UTF_8));
        String script = ComputeCloudConfig.toScript(Map.of(), List.of(), List.of(part), "opc").text()
                .replace("/var/lib/cloud/instance/scripts", scripts.toString());

        String output = run(script);

        assertTrue(output.contains("floci-oci: user_data part part-001 could not be written; exit"), output);
        assertFalse(output.contains("failed with exit"), output);
        assertFalse(Files.exists(marker), output);
    }
}
