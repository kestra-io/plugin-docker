package io.kestra.plugin.docker.sandbox;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxScriptTest {

    @Test
    void shouldSetSecretsBeforeCreateAndCreateBeforeExecWhenSecretsAreGiven() {
        var script = build(".", null, null, List.of(), Map.of("openai", "v"), false, List.of("echo")).script();

        var set = script.indexOf("secret set");
        var create = script.indexOf("sbx --no-input create");
        var exec = script.indexOf("sbx --no-input exec");

        assertThat(set, greaterThan(-1));
        assertThat(set, lessThan(create));
        assertThat(create, lessThan(exec));
    }

    @Test
    void shouldMountWorkingDirectoryWhenWorkspaceIsDefault() {
        var script = build(".", null, null, List.of(), Map.of(), false, List.of("echo")).script();

        assertThat(script, containsString("WORKSPACE_DIR=\"$PWD\"\n"));
        assertThat(script, not(containsString("mkdir")));
    }

    @Test
    void shouldCreateWorkspaceSubdirectoryWhenWorkspaceIsNested() {
        var script = build("repo/app", null, null, List.of(), Map.of(), false, List.of("echo")).script();

        assertThat(script, containsString("WORKSPACE_DIR=\"$PWD/\"'repo/app'\nmkdir -p -- \"$WORKSPACE_DIR\"\n"));
    }

    @Test
    void shouldOmitOptionalCreateFlagsWhenTheyAreNotSet() {
        var script = build(".", null, null, List.of(), Map.of(), false, List.of("echo")).script();

        assertThat(script, containsString("sbx --no-input create --no-progress --name 'sbx-1' 'shell' \"$WORKSPACE_DIR\"\n"));
    }

    @Test
    void shouldAddResourceAndNetworkFlagsInOrderWhenTheyAreSet() {
        var script = build(".", 4, "2g", List.of("a.example.com", "10.0.0.0/8"), Map.of(), false, List.of("echo")).script();

        assertThat(script, containsString(" --cpus 4 -m '2g' --deny-network 'a.example.com' --deny-network '10.0.0.0/8' 'shell'"));
    }

    @Test
    void shouldMapSecretsToEnvVarsInServiceOrderWhenSeveralSecretsAreGiven() {
        var secrets = new LinkedHashMap<String, String>();
        secrets.put("zeta", "value-z");
        secrets.put("alpha", "value-a");

        var result = build(".", null, null, List.of(), secrets, false, List.of("echo"));

        assertThat(result.secretEnv(), is(Map.of("__KESTRA_SBX_SECRET_0", "value-a", "__KESTRA_SBX_SECRET_1", "value-z")));
        assertThat(
            result.script(), containsString(
                "printf '%s' \"$__KESTRA_SBX_SECRET_0\" | sbx --no-input secret set 'alpha' --sandbox 'sbx-1' --force\nunset __KESTRA_SBX_SECRET_0\n"
            )
        );
        assertThat(result.script(), not(containsString("value-a")));
        assertThat(result.script(), not(containsString("value-z")));
    }

    @Test
    void shouldCleanUpSandboxAndEverySecretWhenScriptExitsOrIsSignalled() {
        var secrets = new LinkedHashMap<String, String>();
        secrets.put("alpha", "a");
        secrets.put("zeta", "z");

        var script = build(".", null, null, List.of(), secrets, false, List.of("echo")).script();

        assertThat(script, containsString("trap cleanup EXIT\ntrap 'exit 143' TERM\ntrap 'exit 130' INT\n"));
        assertThat(script, containsString("sbx --no-input rm --force 'sbx-1' >/dev/null 2>&1 || true"));
        assertThat(script, containsString("sbx --no-input secret rm 'alpha' --sandbox 'sbx-1' -f"));
        assertThat(script, containsString("sbx --no-input secret rm 'zeta' --sandbox 'sbx-1' -f"));
    }

    @Test
    void shouldSkipCleanupWhenSandboxIsKept() {
        var script = build(".", null, null, List.of(), Map.of("alpha", "a"), true, List.of("echo")).script();

        assertThat(script, not(containsString("trap")));
        assertThat(script, not(containsString("rm --force")));
        assertThat(script, not(containsString("secret rm")));
        assertThat(script, containsString("secret set 'alpha'"));
    }

    @Test
    void shouldQuoteArgumentsLiterallyAndRunInBackgroundWhenCommandHasShellMetacharacters() {
        var script = build(".", null, null, List.of(), Map.of(), false, List.of("echo", "$(touch pwned)", "it's", "a b; rm -rf /", "`id`")).script();

        assertThat(script, containsString("-- 'echo' '$(touch pwned)' 'it'\\''s' 'a b; rm -rf /' '`id`' &"));
        assertThat(script, endsWith("&\nchild=$!\nwait \"$child\"\n"));
    }

    @Test
    void shouldGenerateValidShellSyntaxWhenAllOptionsAreSet(@TempDir Path tempDir) throws Exception {
        var script = build("repo", 2, "512m", List.of("a.example.com"), Map.of("openai", "v"), false, List.of("echo", "it's")).script();
        var file = Files.writeString(tempDir.resolve("script.sh"), script);

        var process = new ProcessBuilder("sh", "-n", file.toString()).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "sh -n timed out");
        assertThat(output, process.exitValue(), is(0));
    }

    private static SandboxScript.Result build(
        String workspace,
        Integer cpus,
        String memory,
        List<String> denyNetwork,
        Map<String, String> secrets,
        boolean keepSandbox,
        List<String> command) {
        return SandboxScript.build(
            new SandboxScript.Spec("sbx-1", "shell", workspace, cpus, memory, denyNetwork, secrets, command, keepSandbox)
        );
    }
}
