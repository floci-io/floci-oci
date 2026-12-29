package io.floci.oci.services.compute;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ComputeUserDataTest {

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] gzip(byte[] bytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream zip = new GZIPOutputStream(out)) {
            zip.write(bytes);
        }
        return out.toByteArray();
    }

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = ComputeUserDataTest.class.getResourceAsStream("/compute-user-data/" + name)) {
            assertNotNull(in, name);
            return in.readAllBytes();
        }
    }

    @Test
    void base64IsDecodedAndAValueThatIsNotBase64IsKept() {
        assertEquals("#!/bin/sh\n", text(ComputeUserData.decode("IyEvYmluL3NoCg==")));
        assertEquals("#!/bin/sh", text(ComputeUserData.decode("#!/bin/sh")));
    }

    @Test
    void gzippedUserDataIsInflatedByteForByte() throws IOException {
        byte[] script = bytes("#!/bin/sh\nprintf 'café\\n'\n");
        String value = Base64.getEncoder().encodeToString(gzip(script));
        assertArrayEquals(script, ComputeUserData.payload(value));
        assertFalse(ComputeUserData.isMime(script));
    }

    @Test
    void gzipPastTheCapIsRefused() throws IOException {
        byte[] big = new byte[ComputeUserData.MAX_DECOMPRESSED_BYTES + 1];
        byte[] zipped = gzip(big);
        assertThrows(IllegalArgumentException.class, () -> ComputeUserData.gunzip(zipped));
        assertThrows(IllegalArgumentException.class, () -> ComputeUserData.gunzip(new byte[] {0x1f, (byte) 0x8b, 1, 2}));
    }

    @Test
    void mimeboundaryFixtureSplitsIntoItsTwoParts() throws IOException {
        byte[] body = fixture("mimeboundary.txt");
        assertTrue(ComputeUserData.isMime(body));

        ComputeUserData.Message message = ComputeUserData.read(body);

        assertEquals(List.of(), message.skipped());
        assertEquals(2, message.parts().size());
        ComputeUserData.Part config = message.parts().get(0);
        ComputeUserData.Part shell = message.parts().get(1);
        assertEquals("text/cloud-config", config.type());
        assertEquals("part-001", config.filename());
        assertTrue(text(config.body()).startsWith("#cloud-config\n"));
        assertEquals("text/x-shellscript", shell.type());
        assertEquals("part-002", shell.filename());
        assertEquals("#!/bin/bash\nset -e\necho \"agent update begins\"\necho from-shell-part > /tmp/shell-marker\n",
                text(shell.body()));
    }

    @Test
    void goMultipartCrlfFormKeepsFilenamesAndBodies() {
        String body = String.join("\r\n",
                "Content-Type: multipart/mixed; boundary=\"MIMEBOUNDARY\"",
                "MIME-Version: 1.0",
                "",
                "--MIMEBOUNDARY",
                "Content-Disposition: attachment; filename=\"cloudinit.ps1\"",
                "Content-Transfer-Encoding: 7bit",
                "Content-Type: text/x-shellscript",
                "Mime-Version: 1.0",
                "",
                "#ps1_sysnative",
                "Write-Host hi",
                "--MIMEBOUNDARY",
                "Content-Disposition: attachment; filename=\"cloud init.yml\"",
                "Content-Transfer-Encoding: 7bit",
                "Content-Type: text/cloud-config",
                "Mime-Version: 1.0",
                "",
                "#cloud-config",
                "runcmd: [echo hi]",
                "--MIMEBOUNDARY--",
                "");

        ComputeUserData.Message message = ComputeUserData.read(bytes(body));

        assertEquals(2, message.parts().size());
        assertEquals("cloudinit.ps1", message.parts().get(0).filename());
        assertEquals("#ps1_sysnative\r\nWrite-Host hi", text(message.parts().get(0).body()));
        assertEquals("cloud_init.yml", message.parts().get(1).filename(), "the file name is sanitized");
        assertEquals("text/cloud-config", message.parts().get(1).type());
    }

    @Test
    void makeMimeStyleWithQuotedBoundaryFoldedHeadersAndABase64Part() {
        String boundary = "===============4291038100093549216==";
        String encoded = Base64.getMimeEncoder().encodeToString(bytes("#!/bin/sh\necho b64 > /tmp/b64\n"));
        String body = String.join("\n",
                "Content-Type: multipart/mixed;",
                " boundary=\"" + boundary + "\"",
                "MIME-Version: 1.0",
                "",
                "This is the preamble.",
                "--" + boundary,
                "Content-Type: text/x-shellscript;",
                "\tcharset=\"us-ascii\"",
                "MIME-Version: 1.0",
                "Content-Transfer-Encoding: base64",
                "Content-Disposition: attachment;",
                " filename=\"setup.sh\"",
                "",
                encoded,
                "",
                "--" + boundary + "--",
                "This is the epilogue.",
                "");

        ComputeUserData.Message message = ComputeUserData.read(bytes(body));

        assertEquals(1, message.parts().size());
        ComputeUserData.Part part = message.parts().get(0);
        assertEquals("text/x-shellscript", part.type());
        assertEquals("setup.sh", part.filename());
        assertEquals("#!/bin/sh\necho b64 > /tmp/b64\n", text(part.body()));
    }

    @Test
    void wholeBodyGzipOfAMultipartMessage() throws IOException {
        byte[] zipped = gzip(fixture("mimeboundary.txt"));
        byte[] payload = ComputeUserData.payload(Base64.getEncoder().encodeToString(zipped));

        assertTrue(ComputeUserData.isMime(payload));
        assertEquals(2, ComputeUserData.read(payload).parts().size());
    }

    @Test
    void gzipBase64PartIsInflatedAndSniffed() throws IOException {
        String encoded = Base64.getEncoder().encodeToString(gzip(bytes("#cloud-boothook\n#!/bin/sh\necho early\n")));
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "Content-Type: application/x-gzip",
                "Content-Transfer-Encoding: base64",
                "",
                encoded,
                "--XYZ--");

        ComputeUserData.Part part = ComputeUserData.read(bytes(body)).parts().get(0);

        assertEquals("text/cloud-boothook", part.type());
        assertEquals("#cloud-boothook\n#!/bin/sh\necho early\n", text(part.body()));
    }

    @Test
    void untypedAndPlainPartsAreTypedByTheirFirstLine() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "",
                "#!/bin/sh",
                "echo untyped",
                "--XYZ",
                "Content-Type: text/plain",
                "",
                "#cloud-config-archive",
                "- type: text/x-shellscript",
                "--XYZ",
                "Content-Type: text/plain",
                "",
                "just text",
                "--XYZ--");

        List<ComputeUserData.Part> parts = ComputeUserData.read(bytes(body)).parts();

        assertEquals(List.of("text/x-shellscript", "text/cloud-config-archive", "text/plain"),
                parts.stream().map(ComputeUserData.Part::type).toList());
    }

    @Test
    void nestedMultipartIsFlattenedInOrderUpToDepthThree() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=OUTER",
                "MIME-Version: 1.0",
                "",
                "--OUTER",
                "Content-Type: multipart/mixed; boundary=INNER",
                "",
                "--INNER",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo one",
                "--INNER",
                "Content-Type: multipart/mixed; boundary=DEEPER",
                "",
                "--DEEPER",
                "Content-Type: multipart/mixed; boundary=DEEPEST",
                "",
                "--DEEPEST",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo too deep",
                "--DEEPEST--",
                "--DEEPER--",
                "--INNER--",
                "--OUTER",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo two",
                "--OUTER--");

        ComputeUserData.Message message = ComputeUserData.read(bytes(body));

        assertEquals(List.of("#!/bin/sh\necho one", "#!/bin/sh\necho two"),
                message.parts().stream().map(part -> text(part.body())).toList());
        assertEquals(1, message.skipped().size());
        assertTrue(message.skipped().get(0).contains("nested deeper than 3"), message.skipped().toString());
    }

    @Test
    void aMultipartWithoutABoundaryIsRefused() {
        byte[] body = bytes("Content-Type: multipart/mixed\nMIME-Version: 1.0\n\n--X\n\n#!/bin/sh\n--X--\n");
        assertTrue(ComputeUserData.isMime(body));
        assertThrows(IllegalArgumentException.class, () -> ComputeUserData.read(body));
    }

    @Test
    void aMissingCloseDelimiterKeepsTheLastPart() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "",
                "--XYZ",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo last",
                "");

        List<ComputeUserData.Part> parts = ComputeUserData.read(bytes(body)).parts();

        assertEquals(1, parts.size());
        assertEquals("#!/bin/sh\necho last\n", text(parts.get(0).body()));
    }

    @Test
    void unsupportedTypesAreSkippedAndReported() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "Content-Type: text/x-include-url",
                "",
                "#include https://example.com/user-data",
                "--XYZ",
                "Content-Type: text/x-shellscript",
                "Content-Transfer-Encoding: x-uuencode",
                "",
                "#!/bin/sh",
                "--XYZ",
                "Content-Type: text/part-handler",
                "",
                "#part-handler",
                "--XYZ",
                "Content-Type: text/jinja2",
                "",
                "## template: jinja",
                "--XYZ",
                "",
                "#include-once https://example.com/once",
                "--XYZ--");

        ComputeUserData.Applied applied = ComputeUserData.apply(ComputeUserData.read(bytes(body)), "opc");

        assertNull(applied.script(), "nothing in the message runs");
        assertEquals(List.of("part-002 (x-uuencode)", "part-001 (text/x-include-url)",
                "part-003 (text/part-handler)", "part-004 (text/jinja2)", "part-005 (text/x-include-once-url)"),
                applied.skipped());
    }

    @Test
    void applyMergesConfigsAndNotesACustomMerge() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "",
                "--XYZ",
                "Content-Type: text/cloud-config",
                "",
                "#cloud-config",
                "runcmd: [echo first]",
                "final_message: one",
                "--XYZ",
                "Content-Type: text/cloud-config",
                "",
                "#cloud-config",
                "merge_how: 'list(append)+dict(recurse_array)+str()'",
                "runcmd: [echo second]",
                "--XYZ",
                "Content-Type: text/cloud-boothook",
                "",
                "#cloud-boothook",
                "#!/bin/sh",
                "echo boot",
                "--XYZ--");

        ComputeUserData.Applied applied = ComputeUserData.apply(ComputeUserData.read(bytes(body)), "opc");

        String script = applied.script().text();
        assertFalse(script.contains("echo first"), "the later runcmd list replaces the earlier one");
        assertTrue(script.contains("sh -c 'echo second'"));
        assertTrue(script.contains("echo 'one'"));
        assertEquals(List.of(), applied.script().ignored(), "merge_how is not reported as an unknown key");
        assertEquals(1, applied.notes().size());
        assertTrue(applied.notes().get(0).contains("merge_how"));
        String boothook = Base64.getEncoder().encodeToString(bytes("#!/bin/sh\necho boot"));
        assertTrue(script.contains(boothook), "the boothook header line is stripped: " + script);
    }

    @Test
    void writeFilesOfTheWrongShapeDoesNotStopTheShellPartBesideIt() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "",
                "--XYZ",
                "Content-Type: text/cloud-config",
                "",
                "#cloud-config",
                "write_files: {path: /etc/app.conf}",
                "--XYZ",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo part",
                "--XYZ--");

        ComputeUserData.Applied applied = ComputeUserData.apply(ComputeUserData.read(bytes(body)), "opc");

        String script = applied.script().text();
        assertEquals(List.of("write_files (#cloud-config write_files must be a list)"), applied.script().ignored());
        assertTrue(script.contains(encoded("#!/bin/sh\necho part")), script);
    }

    @Test
    void mimeIsDetectedByCloudInitsOwnTest() {
        assertTrue(ComputeUserData.isMime(bytes("Content-Type: multipart/mixed; boundary=X\nmime-VERSION: 1.0\n")));
        assertTrue(ComputeUserData.isMime(bytes("#!/bin/sh\ncat <<EOF\nMIME-Version: 1.0\nEOF\n")),
                "cloud-init looks for mime-version: anywhere in the first 4 KiB");
        assertFalse(ComputeUserData.isMime(bytes("Content-Type: multipart/mixed; boundary=X\n\n--X\n")),
                "without MIME-Version cloud-init does not read the body as MIME");
        byte[] late = new byte[5000];
        Arrays.fill(late, (byte) 'x');
        System.arraycopy(bytes("MIME-Version:"), 0, late, 4500, 13);
        assertFalse(ComputeUserData.isMime(late));
    }

    @Test
    void quotedPrintablePartsAreDecoded() {
        assertEquals("a=b caf\u00e9\nlong line", new String(ComputeUserData.quotedPrintable(
                bytes("a=3Db caf=C3=A9\nlong =\r\nline")), StandardCharsets.UTF_8));
        assertEquals("=zz", text(ComputeUserData.quotedPrintable(bytes("=zz="))), "a trailing = is a soft line break");
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "Content-Type: text/x-shellscript",
                "Content-Transfer-Encoding: quoted-printable",
                "",
                "#!/bin/sh",
                "echo a=3Db",
                "--XYZ--");

        List<ComputeUserData.Part> parts = ComputeUserData.read(bytes(body)).parts();

        assertEquals(1, parts.size());
        assertEquals("#!/bin/sh\necho a=b", text(parts.get(0).body()));
    }

    @Test
    void aNestedMultipartWithoutABoundaryIsSkippedAndItsSiblingsKept() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=OUTER",
                "MIME-Version: 1.0",
                "",
                "--OUTER",
                "Content-Type: multipart/mixed",
                "",
                "--X",
                "",
                "#!/bin/sh",
                "--OUTER",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo sibling",
                "--OUTER--");

        ComputeUserData.Message message = ComputeUserData.read(bytes(body));

        assertEquals(1, message.parts().size());
        assertEquals("#!/bin/sh\necho sibling", text(message.parts().get(0).body()));
        assertEquals(List.of("part-001 (multipart user_data has no boundary)"), message.skipped());
    }

    @Test
    void theGzipPartsOfAMessageShareOneInflationBudget() throws IOException {
        byte[] half = new byte[ComputeUserData.MAX_DECOMPRESSED_BYTES / 2 + 1];
        Arrays.fill(half, (byte) 'x');
        String zipped = Base64.getMimeEncoder().encodeToString(gzip(half));
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "Content-Type: application/gzip",
                "Content-Transfer-Encoding: base64",
                "",
                zipped,
                "--XYZ",
                "Content-Type: application/gzip",
                "Content-Transfer-Encoding: base64",
                "",
                zipped,
                "--XYZ--");

        ComputeUserData.Message message = ComputeUserData.read(bytes(body));

        assertEquals(1, message.parts().size(), "each part fits alone, both together do not");
        assertEquals(List.of("part-002 (the gzip parts of user_data inflate past "
                + ComputeUserData.MAX_DECOMPRESSED_BYTES + " bytes together)"), message.skipped());
    }

    @Test
    void aMergeTypeHeaderIsNotedAndAPerBootScriptIsNot() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "Content-Type: text/cloud-config",
                "X-Merge-Type: list(append)+dict(recurse_array)+str()",
                "",
                "#cloud-config",
                "runcmd: [echo a]",
                "--XYZ",
                "Content-Type: text/x-shellscript-per-boot",
                "",
                "#!/bin/sh",
                "echo every boot",
                "--XYZ--");

        ComputeUserData.Message message = ComputeUserData.read(bytes(body));
        ComputeUserData.Applied applied = ComputeUserData.apply(message, "opc");

        assertEquals("list(append)+dict(recurse_array)+str()", message.parts().get(0).mergeType());
        assertEquals(List.of("part-001 sets the Merge-Type header; the default merge was used"), applied.notes());
        assertNotNull(applied.script());
    }

    @Test
    void theEveryBootScriptHoldsBoothooksBootcmdAndPerBootPartsOnly() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "Content-Type: text/cloud-boothook",
                "",
                "#cloud-boothook",
                "echo hook",
                "--XYZ",
                "Content-Type: text/cloud-config",
                "",
                "#cloud-config",
                "bootcmd: [echo early]",
                "runcmd: [echo once]",
                "--XYZ",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo first boot",
                "--XYZ",
                "Content-Type: text/x-shellscript-per-boot",
                "",
                "#!/bin/sh",
                "echo every boot",
                "--XYZ--");

        ComputeUserData.Applied applied = ComputeUserData.apply(ComputeUserData.read(bytes(body)), "opc");

        String first = applied.script().text();
        assertTrue(first.contains("echo once") && first.contains(encoded("#!/bin/sh\necho first boot")));
        assertTrue(first.contains(encoded("#!/bin/sh\necho every boot")), "per-boot parts run on the first boot too");
        String again = applied.everyBoot().text();
        int hook = again.indexOf(encoded("echo hook"));
        int bootcmd = again.indexOf("'echo early'");
        int perBoot = again.indexOf(encoded("#!/bin/sh\necho every boot"));
        assertTrue(hook >= 0 && bootcmd >= 0 && perBoot >= 0, again);
        assertTrue(hook < bootcmd && bootcmd < perBoot, again);
        assertFalse(again.contains("echo once"), again);
        assertFalse(again.contains(encoded("#!/bin/sh\necho first boot")), again);
    }

    @Test
    void userDataWithNothingPerBootRunsNothingAgain() {
        String body = String.join("\n",
                "Content-Type: multipart/mixed; boundary=XYZ",
                "MIME-Version: 1.0",
                "",
                "--XYZ",
                "Content-Type: text/x-shellscript",
                "",
                "#!/bin/sh",
                "echo first boot",
                "--XYZ",
                "Content-Type: text/cloud-config",
                "",
                "#cloud-config",
                "runcmd: [echo once]",
                "--XYZ--");

        ComputeUserData.Applied applied = ComputeUserData.apply(ComputeUserData.read(bytes(body)), "opc");

        assertNotNull(applied.script());
        assertNull(applied.everyBoot());
    }

    private static String encoded(String part) {
        return Base64.getEncoder().encodeToString(bytes(part));
    }
}
