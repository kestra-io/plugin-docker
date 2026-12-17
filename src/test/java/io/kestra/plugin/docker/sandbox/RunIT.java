package io.kestra.plugin.docker.sandbox;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTaskException;
import io.kestra.core.models.tasks.runners.TaskException;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.core.runner.Process;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@KestraTest
@SandboxTest
class RunIT {

    private static final String SECRET_SERVICE = "openai";
    private static final String FAKE_SECRET = "sk-it-not-a-real-key";

    @Inject
    RunContextFactory runContextFactory;

    @Test
    void runsCommandCapturesOutputFileAndCleansUpSandbox() throws Exception {
        var sandboxName = uniqueName("ok");
        var task = task(sandboxName)
            .workspace(Property.ofValue("sub"))
            .denyNetwork(Property.ofValue(List.of("192.0.2.1/32")))
            .command(Property.ofValue(List.of("sh", "-c", "echo 'hello-from-sbx' > out.txt")))
            .outputFiles(Property.ofValue(List.of("sub/out.txt")))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        try {
            var output = task.run(runContext);

            assertThat(output.getExitCode(), is(0));
            assertTrue(output.getOutputFiles().containsKey("sub/out.txt"));
            try (var in = runContext.storage().getFile(output.getOutputFiles().get("sub/out.txt"))) {
                assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8).strip(), is("hello-from-sbx"));
            }
            assertThat(sandboxExists(sandboxName), is(false));
        } finally {
            cleanUp(sandboxName);
        }
    }

    @Test
    void propagatesNonZeroExitCodeAndCleansUpSandboxOnFailure() throws Exception {
        var sandboxName = uniqueName("err");
        var task = task(sandboxName)
            .command(Property.ofValue(List.of("sh", "-c", "echo 'boom' >&2; exit 42")))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        try {
            var exception = assertThrows(RunnableTaskException.class, () -> task.run(runContext));

            assertThat(((TaskException) exception.getCause()).getExitCode(), is(42));
            assertThat(sandboxExists(sandboxName), is(false));
        } finally {
            cleanUp(sandboxName);
        }
    }

    @Test
    void setsScopedSecretAndRemovesItOnSuccess() throws Exception {
        var sandboxName = uniqueName("sec");
        var task = task(sandboxName)
            .secrets(Property.ofValue(Map.of(SECRET_SERVICE, FAKE_SECRET)))
            .command(Property.ofValue(List.of("echo", "ok")))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        try {
            var output = task.run(runContext);

            assertThat(output.getExitCode(), is(0));
            assertThat(sandboxExists(sandboxName), is(false));
            assertThat(secretScopedTo(sandboxName), is(false));
        } finally {
            cleanUp(sandboxName);
        }
    }

    @Test
    void keepsSandboxAndSecretWhenRequested() throws Exception {
        var sandboxName = uniqueName("keep");
        var task = task(sandboxName)
            .keepSandbox(Property.ofValue(true))
            .secrets(Property.ofValue(Map.of(SECRET_SERVICE, FAKE_SECRET)))
            .command(Property.ofValue(List.of("echo", "ok")))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        try {
            var output = task.run(runContext);
            var actualName = (String) output.getVars().get("sandboxName");

            assertThat(output.getExitCode(), is(0));
            assertThat(sandboxExists(actualName), is(true));
            assertThat(secretScopedTo(actualName), is(true));

            sbx("rm", "--force", actualName);

            assertThat(sandboxExists(actualName), is(false));
            assertThat(secretScopedTo(actualName), is(false));
        } finally {
            cleanUp(sandboxName);
        }
    }

    @Test
    void removesScopedSecretWhenCreateFails() throws Exception {
        var sandboxName = uniqueName("nocreate");
        var task = task(sandboxName)
            .memory(Property.ofValue("64m"))
            .secrets(Property.ofValue(Map.of(SECRET_SERVICE, FAKE_SECRET)))
            .command(Property.ofValue(List.of("echo", "never")))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        try {
            assertThrows(RunnableTaskException.class, () -> task.run(runContext));

            assertThat(sandboxExists(sandboxName), is(false));
            assertThat(secretScopedTo(sandboxName), is(false));
        } finally {
            cleanUp(sandboxName);
        }
    }

    private static Run.RunBuilder<?, ?> task(String sandboxName) {
        return Run.builder()
            .id(IdUtils.create())
            .type(Run.class.getName())
            .taskRunner(Process.instance())
            .agent(Property.ofValue("shell"))
            .name(Property.ofValue(sandboxName))
            .cpus(Property.ofValue(1))
            .memory(Property.ofValue("512m"));
    }

    private static String uniqueName(String prefix) {
        return "kestra-it-" + prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static boolean sandboxExists(String sandboxName) throws Exception {
        return sbx("ls", "-q").lines().map(String::strip).anyMatch(name -> name.startsWith(sandboxName));
    }

    private static boolean secretScopedTo(String sandboxName) throws Exception {
        return sbx("secret", "ls").contains(sandboxName);
    }

    private static String sbx(String... arguments) throws Exception {
        var command = new ArrayList<String>(List.of("sbx", "--no-input"));
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Timed out running: " + String.join(" ", command));
        return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void cleanUp(String sandboxName) {
        try {
            var names = sbx("ls", "-q").lines().map(String::strip).filter(name -> name.startsWith(sandboxName)).toList();
            for (var name : names) {
                sbx("rm", "--force", name);
                sbx("secret", "rm", SECRET_SERVICE, "--sandbox", name, "-f");
            }
        } catch (Exception ignored) {
            // Best-effort cleanup must not mask the test result.
        }
    }
}
