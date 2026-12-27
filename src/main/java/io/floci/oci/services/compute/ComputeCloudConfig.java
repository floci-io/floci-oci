package io.floci.oci.services.compute;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Turns {@code #cloud-config} user data into one shell script floci-oci runs as root in the guest,
 * since the platform image containers have no cloud-init. The modules applied, in cloud-init's order:
 * {@code bootcmd}, {@code write_files}, {@code groups}, {@code users}, {@code ssh_authorized_keys},
 * {@code timezone}, {@code package_update}, {@code package_upgrade}, {@code packages},
 * {@code write_files} with {@code defer: true}, {@code runcmd} and {@code final_message}. The field
 * names follow cloud-init's module documentation. Every other key is named in the output log as not
 * applied. As in cloud-init, a module that fails does not stop the ones after it. For MIME multipart
 * user data (see {@link ComputeUserData}) the same script also carries the boothook and shell parts.
 */
final class ComputeCloudConfig {

    static final String HEADER = "#cloud-config";
    static final Set<String> SUPPORTED = Set.of("bootcmd", "write_files", "groups", "users", "ssh_authorized_keys",
            "timezone", "package_update", "package_upgrade", "packages", "runcmd", "final_message");
    private static final String SUDOERS = "/etc/sudoers.d/90-cloud-init-users";
    private static final String MODULE_END = "FLOCI_CLOUD_CONFIG_MODULE_END";
    private static final String BOOTHOOKS_DIR = "/var/lib/cloud/instance/boothooks";
    private static final String SCRIPTS_DIR = "/var/lib/cloud/instance/scripts";

    /** The script and the top-level keys it leaves out. */
    record Script(String text, List<String> ignored) {
    }

    private ComputeCloudConfig() {
    }

    /**
     * The script for {@code userData}, whose default user (the {@code default} entry of {@code users} and
     * the owner of the top-level {@code ssh_authorized_keys}) is {@code defaultUser}.
     *
     * @throws IllegalArgumentException when the YAML is unreadable or not a mapping
     */
    static Script toScript(String userData, String defaultUser) {
        return toScript(parse(userData), List.of(), List.of(), defaultUser);
    }

    /**
     * One script for a whole user data message: the {@code boothooks} first, then the modules of
     * {@code config} through the deferred {@code write_files}, then the shell {@code scripts} in part
     * order, each written to {@code /var/lib/cloud/instance/scripts/} under its part file name and run
     * on its own (a failure is logged and the next part still runs), then {@code runcmd} and
     * {@code final_message}. Part bodies travel base64 encoded, so they reach the guest byte for byte.
     *
     * A module whose value has the wrong shape is left out, named in {@code ignored} and in the
     * log, and the others still apply, as a failing module does not stop the rest in cloud-init.
     */
    static Script toScript(Map<String, Object> config, List<ComputeUserData.Part> boothooks,
            List<ComputeUserData.Part> scripts, String defaultUser) {
        String label = boothooks.isEmpty() && scripts.isEmpty() ? HEADER : "multipart user_data";
        List<String> ignored = new ArrayList<>();
        for (String key : config.keySet()) {
            if (!SUPPORTED.contains(key)) {
                ignored.add(key);
            }
        }
        List<String> lines = new ArrayList<>();
        lines.add("#!/bin/sh");
        lines.add("unset LD_LIBRARY_PATH PYTHONPATH PYTHONHOME");
        lines.add("echo " + quote("floci-oci: applying " + label));
        if (!ignored.isEmpty()) {
            lines.add("echo " + quote("floci-oci: #cloud-config keys not applied: " + String.join(", ", ignored)));
        }
        parts(lines, BOOTHOOKS_DIR, "boothook", boothooks);
        guarded(lines, ignored, "bootcmd", out -> commands(out, "bootcmd", config.get("bootcmd")));
        boolean filesApplied = guarded(lines, ignored, "write_files",
                out -> writeFiles(out, config.get("write_files"), false));
        guarded(lines, ignored, "groups", out -> groups(out, config.get("groups")));
        guarded(lines, ignored, "users", out -> users(out, config.get("users"), defaultUser));
        if (config.get("ssh_authorized_keys") != null) {
            guarded(lines, ignored, "ssh_authorized_keys", out -> authorizedKeys(out, defaultUser,
                    strings(config.get("ssh_authorized_keys"), "ssh_authorized_keys")));
        }
        if (config.get("timezone") instanceof String zone) {
            module(lines, "timezone", List.of(
                    "[ -f /usr/share/zoneinfo/" + zonePath(zone) + " ] && ln -sf /usr/share/zoneinfo/" + zonePath(zone)
                            + " /etc/localtime && echo " + quote(zone) + " > /etc/timezone"));
        }
        guarded(lines, ignored, "packages", out -> packages(out, config));
        if (filesApplied) {
            guarded(lines, ignored, "write_files", out -> writeFiles(out, config.get("write_files"), true));
        }
        parts(lines, SCRIPTS_DIR, "part", scripts);
        guarded(lines, ignored, "runcmd", out -> commands(out, "runcmd", config.get("runcmd")));
        if (config.get("final_message") instanceof String message) {
            lines.add("echo " + quote(message));
        }
        lines.add("echo " + quote("floci-oci: " + label + " applied"));
        return new Script(String.join("\n", lines) + "\n", ignored);
    }

    /**
     * The script for a boot after the first: what cloud-init runs on every boot, the {@code boothooks},
     * the {@code bootcmd} of {@code config} and the {@code text/x-shellscript-per-boot} parts in
     * {@code perBoot}, in that order. Null when there is none of them, so that boot runs nothing.
     */
    static Script everyBoot(Map<String, Object> config, List<ComputeUserData.Part> boothooks,
            List<ComputeUserData.Part> perBoot) {
        if (boothooks.isEmpty() && perBoot.isEmpty() && config.get("bootcmd") == null) {
            return null;
        }
        String label = "user_data for this boot";
        List<String> ignored = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        lines.add("#!/bin/sh");
        lines.add("unset LD_LIBRARY_PATH PYTHONPATH PYTHONHOME");
        lines.add("echo " + quote("floci-oci: applying " + label));
        parts(lines, BOOTHOOKS_DIR, "boothook", boothooks);
        guarded(lines, ignored, "bootcmd", out -> commands(out, "bootcmd", config.get("bootcmd")));
        parts(lines, SCRIPTS_DIR, "part", perBoot);
        lines.add("echo " + quote("floci-oci: " + label + " applied"));
        return new Script(String.join("\n", lines) + "\n", ignored);
    }

    /**
     * The cloud-config parts of one message merged in part order, as cloud-init's default merger for
     * parts ({@code dict(replace)+list()+str()}) does: a top-level key set again takes the later value
     * whole, mapping or not, so the earlier value's subkeys are dropped.
     */
    static Map<String, Object> merge(List<Map<String, Object>> configs) {
        Map<String, Object> merged = new LinkedHashMap<>();
        for (Map<String, Object> config : configs) {
            for (Map.Entry<String, Object> entry : config.entrySet()) {
                merged.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return merged;
    }

    /**
     * The lines of one module, added only when it builds: a value of the wrong shape leaves the
     * module out, names it in {@code ignored} and says so in the output log. Returns whether it was added.
     */
    private static boolean guarded(List<String> lines, List<String> ignored, String key, Consumer<List<String>> module) {
        List<String> out = new ArrayList<>();
        try {
            module.accept(out);
        } catch (IllegalArgumentException e) {
            ignored.add(key + " (" + e.getMessage() + ")");
            lines.add("echo " + quote("floci-oci: " + e.getMessage() + "; " + key + " was not applied"));
            return false;
        }
        lines.addAll(out);
        return true;
    }

    /**
     * Each part written under {@code directory}, made executable and run as root with stdin from
     * {@code /dev/null}. Whatever was at its path is removed first, so a symbolic link left there is
     * replaced rather than followed, and the part runs only when it was written: a failure leaves
     * no older file to run in its place. A body without {@code #!} runs with {@code sh}, as the
     * shell does when exec refuses a file.
     */
    private static void parts(List<String> lines, String directory, String kind, List<ComputeUserData.Part> parts) {
        for (ComputeUserData.Part part : parts) {
            String path = directory + "/" + part.filename();
            lines.add("if sh -e <<'" + MODULE_END + "'");
            lines.add("{");
            lines.add("mkdir -p " + quote(directory));
            lines.add("rm -f " + quote(path));
            lines.add("printf '%s' " + quote(Base64.getEncoder().encodeToString(part.body())) + " | base64 -d > "
                    + quote(path));
            lines.add("chmod 700 " + quote(path));
            lines.add("} </dev/null");
            lines.add(MODULE_END);
            lines.add("then");
            lines.add("  " + quote(path) + " </dev/null || echo " + quote("floci-oci: user_data " + kind + " "
                    + part.filename() + " failed with exit") + " \"$?\"");
            lines.add("else");
            lines.add("  echo " + quote("floci-oci: user_data " + kind + " " + part.filename()
                    + " could not be written; exit") + " \"$?\"");
            lines.add("fi");
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parse(String userData) {
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(userData);
        } catch (YAMLException e) {
            throw new IllegalArgumentException("#cloud-config is not valid YAML: " + e.getMessage(), e);
        }
        if (loaded == null) {
            return Map.of();
        }
        if (!(loaded instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("#cloud-config is not a YAML mapping");
        }
        return (Map<String, Object>) loaded;
    }

    /** {@code bootcmd} and {@code runcmd}: a string runs with {@code sh -c}, a list as its own argv. */
    private static void commands(List<String> lines, String module, Object value) {
        if (value == null) {
            return;
        }
        List<String> body = new ArrayList<>();
        for (Object command : list(value, module)) {
            if (command instanceof List<?> argv) {
                if (argv.isEmpty()) {
                    continue;
                }
                List<String> words = new ArrayList<>();
                for (Object word : argv) {
                    words.add(quote(String.valueOf(word)));
                }
                body.add(String.join(" ", words));
            } else if (command != null) {
                body.add("sh -c " + quote(String.valueOf(command)));
            }
        }
        for (String command : body) {
            lines.add(command + " || echo " + quote("floci-oci: " + module + " command failed with exit") + " \"$?\"");
        }
    }

    /**
     * {@code write_files}: {@code path}, {@code content}, {@code encoding} ({@code b64}/{@code base64}
     * or text), {@code permissions}, {@code owner}, {@code append} and {@code defer}. Gzip encodings
     * are refused in the log.
     */
    private static void writeFiles(List<String> lines, Object value, boolean deferred) {
        if (value == null) {
            return;
        }
        for (Object item : list(value, "write_files")) {
            if (!(item instanceof Map<?, ?> file) || !(file.get("path") instanceof String path)) {
                lines.add("echo 'floci-oci: a write_files entry has no path; skipped'");
                continue;
            }
            if (Boolean.TRUE.equals(file.get("defer")) != deferred) {
                continue;
            }
            String encoding = file.get("encoding") instanceof String text ? text.toLowerCase(Locale.ROOT) : "text/plain";
            String content = file.get("content") == null ? "" : String.valueOf(file.get("content"));
            String base64;
            switch (encoding) {
                case "b64", "base64" -> base64 = content.replaceAll("\\s", "");
                case "text/plain" -> base64 = Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
                default -> {
                    lines.add("echo " + quote("floci-oci: write_files encoding " + encoding + " of " + path
                            + " is not supported; skipped"));
                    continue;
                }
            }
            List<String> body = new ArrayList<>();
            body.add("mkdir -p \"$(dirname " + quote(path) + ")\"");
            body.add("printf '%s' " + quote(base64) + " | base64 -d " + (Boolean.TRUE.equals(file.get("append")) ? ">>" : ">")
                    + " " + quote(path));
            Object permissions = file.get("permissions");
            body.add("chmod " + quote(permissions != null ? String.valueOf(permissions) : "0644") + " " + quote(path));
            if (file.get("owner") instanceof String owner) {
                body.add("chown " + quote(owner) + " " + quote(path));
            }
            module(lines, "write_files " + path, body);
        }
    }

    /** {@code groups}: a group name, or a mapping of a group to its members. */
    private static void groups(List<String> lines, Object value) {
        if (value == null) {
            return;
        }
        for (Object item : list(value, "groups")) {
            if (item instanceof Map<?, ?> named) {
                for (Map.Entry<?, ?> entry : named.entrySet()) {
                    String group = String.valueOf(entry.getKey());
                    List<String> body = new ArrayList<>(List.of(ensureGroup(group)));
                    if (entry.getValue() != null) {
                        for (String member : strings(entry.getValue(), "groups." + group)) {
                            body.add("usermod -aG " + quote(group) + " " + quote(member));
                        }
                    }
                    module(lines, "groups " + group, body);
                }
            } else if (item != null) {
                module(lines, "groups " + item, List.of(ensureGroup(String.valueOf(item))));
            }
        }
    }

    /**
     * {@code users}: {@code default}, or a mapping with {@code name}, {@code gecos}, {@code homedir},
     * {@code shell}, {@code primary_group}, {@code groups}, {@code sudo}, {@code system} and
     * {@code ssh_authorized_keys}. A user gets a password that cannot log in but lets sshd take keys.
     */
    private static void users(List<String> lines, Object value, String defaultUser) {
        if (value == null) {
            return;
        }
        for (Object item : list(value, "users")) {
            if (!(item instanceof Map<?, ?> user)) {
                continue;
            }
            if (!(user.get("name") instanceof String name)) {
                lines.add("echo 'floci-oci: a users entry has no name; skipped'");
                continue;
            }
            List<String> body = new ArrayList<>();
            StringBuilder add = new StringBuilder("useradd");
            add.append(Boolean.TRUE.equals(user.get("system")) ? " -r" : " -m");
            if (user.get("shell") instanceof String shell) {
                add.append(" -s ").append(quote(shell));
            }
            if (user.get("gecos") instanceof String gecos) {
                add.append(" -c ").append(quote(gecos));
            }
            if (user.get("homedir") instanceof String home) {
                add.append(" -d ").append(quote(home));
            }
            if (user.get("primary_group") instanceof String primary) {
                body.add(ensureGroup(primary));
                add.append(" -g ").append(quote(primary));
            }
            body.add("id " + quote(name) + " >/dev/null 2>&1 || " + add + " " + quote(name));
            body.add("usermod -p '*' " + quote(name) + " 2>/dev/null || true");
            if (user.get("groups") != null) {
                for (String group : groupNames(user.get("groups"))) {
                    body.add(ensureGroup(group));
                    body.add("usermod -aG " + quote(group) + " " + quote(name));
                }
            }
            Object sudo = user.get("sudo");
            if (sudo != null && !Boolean.FALSE.equals(sudo)) {
                body.add("mkdir -p /etc/sudoers.d");
                for (String rule : strings(sudo, "users.sudo")) {
                    body.add("printf '%s %s\\n' " + quote(name) + " " + quote(rule) + " >> " + SUDOERS);
                }
                body.add("chmod 440 " + SUDOERS);
            }
            module(lines, "users " + name, body);
            if (user.get("ssh_authorized_keys") != null) {
                authorizedKeys(lines, name, strings(user.get("ssh_authorized_keys"), "users.ssh_authorized_keys"));
            }
        }
    }

    private static void authorizedKeys(List<String> lines, String user, List<String> keys) {
        List<String> body = new ArrayList<>();
        body.add("home=$(getent passwd " + quote(user) + " | cut -d: -f6)");
        body.add("[ -n \"$home\" ]");
        body.add("mkdir -p \"$home/.ssh\"");
        for (String key : keys) {
            body.add("grep -qxF " + quote(key) + " \"$home/.ssh/authorized_keys\" 2>/dev/null || printf '%s\\n' "
                    + quote(key) + " >> \"$home/.ssh/authorized_keys\"");
        }
        body.add("chmod 700 \"$home/.ssh\" && chmod 600 \"$home/.ssh/authorized_keys\"");
        body.add("chown -R " + quote(user) + " \"$home/.ssh\"");
        module(lines, "ssh_authorized_keys " + user, body);
    }

    /**
     * {@code package_update}, {@code package_upgrade} and {@code packages} (a name, or a
     * {@code [name, version]} pair) with the image's package manager.
     */
    private static void packages(List<String> lines, Map<String, Object> config) {
        boolean update = Boolean.TRUE.equals(config.get("package_update"));
        boolean upgrade = Boolean.TRUE.equals(config.get("package_upgrade"));
        List<String> dnf = new ArrayList<>();
        List<String> apt = new ArrayList<>();
        if (config.get("packages") != null) {
            for (Object item : list(config.get("packages"), "packages")) {
                if (item instanceof List<?> pair && pair.size() == 2) {
                    dnf.add(quote(pair.get(0) + "-" + pair.get(1)));
                    apt.add(quote(pair.get(0) + "=" + pair.get(1)));
                } else if (item != null) {
                    dnf.add(quote(String.valueOf(item)));
                    apt.add(quote(String.valueOf(item)));
                }
            }
        }
        if (!update && !upgrade && dnf.isEmpty()) {
            return;
        }
        List<String> body = new ArrayList<>();
        body.add("if command -v dnf >/dev/null 2>&1; then");
        if (update) {
            body.add("  dnf makecache -y");
        }
        if (upgrade) {
            body.add("  dnf upgrade -y");
        }
        if (!dnf.isEmpty()) {
            body.add("  dnf install -y " + String.join(" ", dnf));
        }
        body.add("elif command -v apt-get >/dev/null 2>&1; then");
        body.add("  export DEBIAN_FRONTEND=noninteractive");
        if (update || upgrade || !apt.isEmpty()) {
            body.add("  apt-get update -q");
        }
        if (upgrade) {
            body.add("  apt-get upgrade -y -q");
        }
        if (!apt.isEmpty()) {
            body.add("  apt-get install -y -q " + String.join(" ", apt));
        }
        body.add("else");
        body.add("  echo 'floci-oci: no dnf or apt-get in the image'; false");
        body.add("fi");
        module(lines, "packages", body);
    }

    /**
     * One module in its own {@code sh -e}, read from a quoted here-document, which stops at its first
     * failing step and reports it, then lets the next module run. A subshell would not do: {@code set -e} is ignored inside a command
     * whose status {@code ||} tests.
     */
    private static void module(List<String> lines, String name, List<String> body) {
        lines.add("sh -e <<'" + MODULE_END + "' || echo " + quote("floci-oci: cloud-config " + name
                + " failed with exit") + " \"$?\"");
        // One brace group, parsed whole before it runs, with stdin from /dev/null: a step that reads
        // stdin (a package manager prompt) cannot eat the rest of the here-document.
        lines.add("{");
        lines.addAll(body);
        lines.add("} </dev/null");
        lines.add(MODULE_END);
    }

    private static String ensureGroup(String group) {
        return "getent group " + quote(group) + " >/dev/null || groupadd " + quote(group);
    }

    private static List<String> groupNames(Object value) {
        Set<String> names = new LinkedHashSet<>();
        if (value instanceof String text) {
            for (String part : text.split(",")) {
                if (!part.isBlank()) {
                    names.add(part.strip());
                }
            }
        } else {
            names.addAll(strings(value, "users.groups"));
        }
        return List.copyOf(names);
    }

    private static List<?> list(Object value, String key) {
        if (value instanceof List<?> items) {
            return items;
        }
        if (value instanceof String) {
            return List.of(value);
        }
        throw new IllegalArgumentException("#cloud-config " + key + " must be a list");
    }

    private static List<String> strings(Object value, String key) {
        List<String> result = new ArrayList<>();
        for (Object item : list(value, key)) {
            if (item != null) {
                result.add(String.valueOf(item));
            }
        }
        return result;
    }

    /** {@code value} as one single-quoted shell word. */
    static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /** A timezone name with every character outside {@code [A-Za-z0-9_+/-]} dropped, for a path. */
    private static String zonePath(String zone) {
        return zone.replaceAll("[^A-Za-z0-9_+/-]", "");
    }
}
