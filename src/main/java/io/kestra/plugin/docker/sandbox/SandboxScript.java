package io.kestra.plugin.docker.sandbox;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static io.kestra.plugin.docker.ShellQuote.quote;

final class SandboxScript {
    private static final String SECRET_ENV_PREFIX = "__KESTRA_SBX_SECRET_";

    private SandboxScript() {
    }

    static Result build(Spec spec) {
        var name = quote(spec.sandboxName());
        // Sorted so that the script and the secret env var indexes are deterministic.
        var secrets = new TreeMap<>(spec.secrets());
        var script = new StringBuilder("set -eu\nchild=\"\"\n");
        if (!spec.keepSandbox()) {
            appendCleanupTrap(script, name, secrets.keySet());
        }
        appendNameOutput(script, spec.sandboxName());
        var secretEnv = appendSecrets(script, name, secrets);
        appendWorkspace(script, spec.workspaceSubpath());
        appendCreate(script, name, spec);
        appendExec(script, name, spec.command());
        return new Result(script.toString(), Map.copyOf(secretEnv));
    }

    private static void appendNameOutput(StringBuilder script, String sandboxName) {
        var output = "::{\"outputs\":{\"sandboxName\":\"" + sandboxName + "\"}}::";
        script.append("printf '%s\\n' ").append(quote(output)).append("\n");
    }

    // TERM and INT exit so that the EXIT trap always runs the cleanup.
    private static void appendCleanupTrap(StringBuilder script, String name, Set<String> services) {
        script.append("cleanup() {\n")
            .append("  if [ -n \"$child\" ]; then\n")
            .append("    kill \"$child\" >/dev/null 2>&1 || true\n")
            .append("  fi\n")
            .append("  sbx --no-input rm --force ").append(name).append(" >/dev/null 2>&1 || true\n");
        for (var service : services) {
            script.append("  sbx --no-input secret rm ").append(quote(service))
                .append(" --sandbox ").append(name)
                .append(" -f >/dev/null 2>&1 || true\n");
        }
        script.append("}\n")
            .append("trap cleanup EXIT\n")
            .append("trap 'exit 143' TERM\n")
            .append("trap 'exit 130' INT\n");
    }

    // Secrets reach sbx over stdin from an env var that is unset right away, never as arguments.
    private static Map<String, String> appendSecrets(StringBuilder script, String name, Map<String, String> secrets) {
        var secretEnv = new LinkedHashMap<String, String>();
        var index = 0;
        for (var entry : secrets.entrySet()) {
            var envVar = SECRET_ENV_PREFIX + index++;
            secretEnv.put(envVar, entry.getValue());
            script.append("printf '%s' \"$").append(envVar).append("\" | ")
                .append("sbx --no-input secret set ").append(quote(entry.getKey()))
                .append(" --sandbox ").append(name)
                .append(" --force\n")
                .append("unset ").append(envVar).append("\n");
        }
        return secretEnv;
    }

    private static void appendWorkspace(StringBuilder script, String workspaceSubpath) {
        if (".".equals(workspaceSubpath)) {
            script.append("WORKSPACE_DIR=\"$PWD\"\n");
            return;
        }
        script.append("WORKSPACE_DIR=\"$PWD/\"").append(quote(workspaceSubpath)).append("\n")
            .append("mkdir -p -- \"$WORKSPACE_DIR\"\n");
    }

    private static void appendCreate(StringBuilder script, String name, Spec spec) {
        script.append("sbx --no-input create --no-progress --name ").append(name);
        if (spec.cpus() != null) {
            script.append(" --cpus ").append(spec.cpus());
        }
        if (spec.memory() != null) {
            script.append(" -m ").append(quote(spec.memory()));
        }
        for (var pattern : spec.denyNetwork()) {
            script.append(" --deny-network ").append(quote(pattern));
        }
        script.append(" ").append(quote(spec.agent())).append(" \"$WORKSPACE_DIR\"\n");
    }

    // Running exec in the background and waiting lets the traps fire as soon as a signal arrives.
    private static void appendExec(StringBuilder script, String name, List<String> command) {
        script.append("sbx --no-input exec --no-progress ").append(name).append(" --");
        for (var argument : command) {
            script.append(" ").append(quote(argument));
        }
        script.append(" &\nchild=$!\nwait \"$child\"\n");
    }

    record Spec(
        String sandboxName,
        String agent,
        String workspaceSubpath,
        Integer cpus,
        String memory,
        List<String> denyNetwork,
        Map<String, String> secrets,
        List<String> command,
        boolean keepSandbox) {
    }

    record Result(String script, Map<String, String> secretEnv) {
    }
}
