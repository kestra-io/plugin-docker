package io.kestra.plugin.docker.sandbox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTaskException;
import io.kestra.core.models.tasks.runners.TaskException;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.core.runner.Process;
import io.kestra.plugin.scripts.runner.docker.Docker;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@KestraTest
class RunTest {

    private static final String SECRET_SET_DISCARDS_STDIN = "secret) if [ \"$1\" = \"set\" ]; then cat >/dev/null; fi ;;";

    @Inject
    RunContextFactory runContextFactory;

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    QueueInterface<LogEntry> logQueue;

    @ParameterizedTest
    @ValueSource(strings = { "ab", "my-sandbox", "sbx.v1-test", "A1.b2-C3" })
    void shouldAcceptSandboxNameWhenValid(String name) {
        assertThat(Run.validateSandboxName(name), is(name));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "a", "my_sandbox", "-bad", "bad-", ".bad", "bad.", "a..b", "a b", "sändbox", "default", "DEFAULT", "con", "NUL", "com1", "LPT9" })
    void shouldRejectSandboxNameWhenMalformedOrReserved(String name) {
        assertThrows(IllegalArgumentException.class, () -> Run.validateSandboxName(name));
    }

    @Test
    void shouldEnforceSixtyThreeCharacterLimitWhenNameIsAtTheBoundary() {
        var longest = "a".repeat(63);

        assertThat(Run.validateSandboxName(longest), is(longest));
        assertThrows(IllegalArgumentException.class, () -> Run.validateSandboxName("a".repeat(64)));
    }

    @Test
    void shouldGenerateUniqueNameWhenNameIsOmittedOrBlank() throws Exception {
        var omitted = baseTask().build();
        var blank = baseTask().name(Property.ofValue("   ")).build();

        var first = omitted.resolveSandboxName(contextFor(omitted));
        var second = omitted.resolveSandboxName(contextFor(omitted));
        var third = blank.resolveSandboxName(contextFor(blank));

        assertThat(Run.validateSandboxName(first), is(first));
        assertThat(Run.validateSandboxName(third), is(third));
        assertThat(first, not(is(second)));
        assertThat(first, not(is(third)));
    }

    @Test
    void shouldGiveEachRunItsOwnNameWhenNameIsFixed() throws Exception {
        var task = baseTask().name(Property.ofValue("a".repeat(63))).build();

        var first = task.resolveSandboxName(contextFor(task));
        var second = task.resolveSandboxName(contextFor(task));

        assertThat(first, not(is(second)));
        assertThat(Run.validateSandboxName(first), is(first));
    }

    @Test
    void shouldResolveWorkspaceWhenRelativeAndInsideWorkingDirectory() throws Exception {
        assertThat(resolveWorkspace(null), is("."));
        assertThat(resolveWorkspace("  "), is("."));
        assertThat(resolveWorkspace("repo/app"), is("repo/app"));
        assertThat(resolveWorkspace("a/../b"), is("b"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "/etc", "../outside" })
    void shouldRejectWorkspaceWhenAbsoluteOrOutsideWorkingDirectory(String workspace) {
        assertRejectedWith(baseTask().workspace(Property.ofValue(workspace)), "workspace");
    }

    @Test
    void shouldRenderPlanWhenPropertiesAreSet() throws Exception {
        var task = baseTask()
            .name(Property.ofValue("sbx-unit-1"))
            .command(Property.ofValue(List.of("echo", "one")))
            .arguments(Property.ofValue(List.of("two")))
            .memory(Property.ofValue("  2g "))
            .denyNetwork(Property.ofValue(List.of(" a.example.com  ")))
            .secrets(Property.ofValue(Map.of("zeta", "value-z", "alpha", "value-a")))
            .build();

        var plan = task.buildExecutionPlan(contextFor(task));

        assertThat(plan.sandboxName(), startsWith("sbx-unit-1-"));
        assertThat(plan.script(), containsString(" -m '2g' --deny-network 'a.example.com' "));
        assertThat(plan.script(), containsString("-- 'echo' 'one' 'two' &"));
        assertThat(plan.script(), not(containsString("value-a")));
        assertThat(plan.secretEnv(), is(Map.of("__KESTRA_SBX_SECRET_0", "value-a", "__KESTRA_SBX_SECRET_1", "value-z")));
    }

    @ParameterizedTest
    @CsvSource(
        {
            "blankAgent, agent",
            "flagAgent, agent",
            "emptyCommand, command",
            "blankCommand, command",
            "zeroCpus, cpus",
            "blankMemory, memory",
            "flagMemory, memory",
            "blankDenyNetwork, denyNetwork",
            "flagDenyNetwork, denyNetwork",
            "blankSecretValue, openai",
            "blankSecretName, secrets",
            "flagSecretName, secrets",
            "duplicateSecret, more than once"
        }
    )
    void shouldRejectPropertyWhenInvalid(String invalidCase, String expectedFragment) {
        Run.RunBuilder<?, ?> builder = switch (invalidCase) {
            case "blankAgent" -> baseTask().agent(Property.ofValue("  "));
            case "flagAgent" -> baseTask().agent(Property.ofValue("--help"));
            case "emptyCommand" -> baseTask().command(Property.ofValue(List.of()));
            case "blankCommand" -> baseTask().command(Property.ofValue(List.of(" ")));
            case "zeroCpus" -> baseTask().cpus(Property.ofValue(0));
            case "blankMemory" -> baseTask().memory(Property.ofValue("  "));
            case "flagMemory" -> baseTask().memory(Property.ofValue("-512m"));
            case "blankDenyNetwork" -> baseTask().denyNetwork(Property.ofValue(List.of("  ")));
            case "flagDenyNetwork" -> baseTask().denyNetwork(Property.ofValue(List.of("--help")));
            case "blankSecretValue" -> baseTask().secrets(Property.ofValue(Map.of("openai", "  ")));
            case "blankSecretName" -> baseTask().secrets(Property.ofValue(Map.of(" ", "value")));
            case "flagSecretName" -> baseTask().secrets(Property.ofValue(Map.of("--help", "value")));
            case "duplicateSecret" -> baseTask().secrets(Property.ofValue(Map.of("openai", "a", " openai", "b")));
            default -> throw new IllegalArgumentException("Unknown case " + invalidCase);
        };

        assertRejectedWith(builder, expectedFragment);
    }

    @Test
    void shouldDelegateKillToRunnerOnceWhenKilledTwice() throws Exception {
        var stopped = new AtomicBoolean();
        var runner = new CancellationProbeDocker(stopped);
        var task = baseTask().taskRunner(runner).build();

        var commands = task.commands(contextFor(task));
        assertThat(commands.getTaskRunner(), sameInstance(runner));

        task.kill();
        task.kill();

        assertThat(stopped.get(), is(true));
    }

    @Test
    void shouldNotThrowWhenKilledBeforeRunStarted() {
        var task = baseTask().build();

        assertDoesNotThrow(task::kill);
    }

    @Test
    void shouldExplainSetupWhenDockerRunnerHasNoImage() {
        var task = baseTask().build();

        var exception = assertThrows(IllegalArgumentException.class, () -> task.run(contextFor(task)));

        assertThat(exception.getMessage(), containsString("containerImage"));
    }

    @Test
    void shouldReturnSandboxNameAndRemoveSandboxWhenCommandSucceeds(@TempDir Path tempDir) throws Exception {
        var sbx = MockSbx.install(tempDir, "");
        var task = processTask(sbx).name(Property.ofValue("mock-sbx-ok")).build();

        var output = task.run(contextFor(task));

        var sandboxName = (String) output.getVars().get("sandboxName");
        var trace = sbx.trace();
        assertThat(output.getExitCode(), is(0));
        assertThat(sandboxName, startsWith("mock-sbx-ok-"));
        assertThat(trace, containsString("CALL:create:"));
        assertThat(trace, containsString("CALL:exec:"));
        assertThat(trace, containsString("CALL:rm:--force " + sandboxName));
        assertThat(trace, not(containsString("CALL:secret:")));
    }

    @Test
    void shouldPassSecretsOverStdinAndCleanUpWhenCommandFails(@TempDir Path tempDir) throws Exception {
        var secretsFile = tempDir.resolve("secrets.txt").toAbsolutePath();
        var sbx = MockSbx.install(
            tempDir,
            "secret) if [ \"$1\" = \"set\" ]; then printf '%s=' \"$2\" >> \"" + secretsFile + "\"; cat >> \"" + secretsFile
                + "\"; echo >> \"" + secretsFile + "\"; fi ;;\n"
                + "exec) exit 42 ;;"
        );
        var task = processTask(sbx)
            .name(Property.ofValue("mock-sbx-42"))
            .secrets(Property.ofValue(Map.of("zeta", "value-z", "alpha", "value-a")))
            .build();

        var logs = new CopyOnWriteArrayList<LogEntry>();
        var stopReceiving = logQueue.receive(msg ->
        {
            if (msg.isLeft() && task.getId().equals(msg.getLeft().getTaskId())) {
                logs.add(msg.getLeft());
            }
        });

        RunnableTaskException exception;
        try {
            exception = assertThrows(RunnableTaskException.class, () -> task.run(contextFor(task)));
        } finally {
            stopReceiving.run();
        }

        var trace = sbx.trace();
        assertThat(((TaskException) exception.getCause()).getExitCode(), is(42));
        assertThat(Files.readAllLines(secretsFile), is(List.of("alpha=value-a", "zeta=value-z")));
        assertThat(trace, containsString("CALL:rm:--force mock-sbx-42-"));
        assertThat(trace, containsString("CALL:secret:rm alpha --sandbox mock-sbx-42-"));
        assertThat(trace, containsString("CALL:secret:rm zeta --sandbox mock-sbx-42-"));
        var allLogs = String.join("\n", logs.stream().map(LogEntry::getMessage).toList());
        assertThat(allLogs, not(containsString("value-a")));
        assertThat(allLogs, not(containsString("value-z")));
    }

    @Test
    void shouldKeepSandboxAndSecretsWhenKeepSandboxIsTrue(@TempDir Path tempDir) throws Exception {
        var sbx = MockSbx.install(tempDir, SECRET_SET_DISCARDS_STDIN);
        var task = processTask(sbx)
            .name(Property.ofValue("mock-kept"))
            .keepSandbox(Property.ofValue(true))
            .secrets(Property.ofValue(Map.of("openai", "sk-keep")))
            .build();

        var output = task.run(contextFor(task));

        var trace = sbx.trace();
        assertThat(output.getExitCode(), is(0));
        assertThat(trace, containsString("CALL:secret:set openai --sandbox mock-kept-"));
        assertThat(trace, containsString("CALL:exec:"));
        assertThat(trace, not(containsString("CALL:rm:")));
        assertThat(trace, not(containsString("CALL:secret:rm")));
    }

    @Test
    void shouldPassArgumentsVerbatimWhenTheyContainShellMetacharacters(@TempDir Path tempDir) throws Exception {
        var argsFile = tempDir.resolve("exec-args.txt");
        var sbx = MockSbx.install(tempDir, "exec) printf '%s\\n' \"$@\" > \"" + argsFile.toAbsolutePath() + "\" ;;");
        var task = processTask(sbx)
            .name(Property.ofValue("mock-args"))
            .command(Property.ofValue(List.of("echo", "$(touch pwned)")))
            .arguments(Property.ofValue(List.of("it's", "a b; rm -rf /")))
            .build();

        task.run(contextFor(task));

        var args = Files.readAllLines(argsFile);
        assertThat(args.get(1), startsWith("mock-args-"));
        assertThat(args.subList(2, args.size()), is(List.of("--", "echo", "$(touch pwned)", "it's", "a b; rm -rf /")));
    }

    @Test
    void shouldPreserveUserEnvAndHideSecretEnvWhenSecretsAreSet(@TempDir Path tempDir) throws Exception {
        var envFile = tempDir.resolve("exec-env.txt");
        var sbx = MockSbx.install(
            tempDir,
            SECRET_SET_DISCARDS_STDIN + "\nexec) env > \"" + envFile.toAbsolutePath() + "\" ;;"
        );
        var task = processTask(sbx)
            .name(Property.ofValue("mock-env"))
            .env(Property.ofValue(Map.of("PATH", sbx.pathEnv().get("PATH"), "MY_FLAG", "enabled")))
            .secrets(Property.ofValue(Map.of("openai", "sk-env")))
            .build();

        task.run(contextFor(task));

        var env = Files.readString(envFile);
        assertThat(env, containsString("MY_FLAG=enabled"));
        assertThat(env, not(containsString("__KESTRA_SBX_SECRET_")));
        assertThat(env, not(containsString("sk-env")));
    }

    @Test
    void shouldRemoveSecretsWhenCreateFails(@TempDir Path tempDir) throws Exception {
        var sbx = MockSbx.install(tempDir, SECRET_SET_DISCARDS_STDIN + "\ncreate) exit 1 ;;");
        var task = processTask(sbx)
            .name(Property.ofValue("mock-fail-create"))
            .secrets(Property.ofValue(Map.of("openai", "sk-temp-key")))
            .build();

        assertThrows(RunnableTaskException.class, () -> task.run(contextFor(task)));

        assertThat(sbx.trace(), containsString("CALL:secret:rm openai --sandbox mock-fail-create-"));
    }

    @Test
    void shouldStopBeforeSbxCreateWhenBeforeCommandsFail() {
        var task = baseTask()
            .taskRunner(Process.instance())
            .beforeCommands(Property.ofValue(List.of("exit 7")))
            .build();

        var exception = assertThrows(RunnableTaskException.class, () -> task.run(contextFor(task)));

        assertThat(((TaskException) exception.getCause()).getExitCode(), is(7));
    }

    @Test
    void shouldRemoveSandboxImmediatelyWhenTaskIsKilled(@TempDir Path tempDir) throws Exception {
        var readyFile = tempDir.resolve("exec-started");
        var sbx = MockSbx.install(tempDir, "exec) echo STARTED > \"" + readyFile.toAbsolutePath() + "\"; exec sleep 30 ;;");
        var task = processTask(sbx)
            .name(Property.ofValue("mock-sbx-kill"))
            .command(Property.ofValue(List.of("sleep", "30")))
            .build();
        var runContext = contextFor(task);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var future = executor.submit(() -> task.run(runContext));
            awaitFile(readyFile);

            var killStart = System.nanoTime();
            task.kill();
            future.cancel(true);

            awaitTrace(sbx, "CALL:rm:--force mock-sbx-kill-");
            var elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - killStart);
            assertTrue(elapsedSeconds < 8, "Cancellation should trigger cleanup fast, took " + elapsedSeconds + "s");
        }
    }

    @Test
    void shouldRunCleanupImmediatelyWhenShellReceivesSigterm(@TempDir Path tempDir) throws Exception {
        var readyFile = tempDir.resolve("exec-started");
        var sbx = MockSbx.install(tempDir, "exec) echo STARTED > \"" + readyFile.toAbsolutePath() + "\"; exec sleep 30 ;;");
        var task = baseTask()
            .name(Property.ofValue("mock-sbx-sigterm"))
            .command(Property.ofValue(List.of("sleep", "30")))
            .build();
        var plan = task.buildExecutionPlan(contextFor(task));

        var builder = new ProcessBuilder("/bin/sh", "-c", plan.script())
            .directory(tempDir.toFile())
            .redirectErrorStream(true);
        builder.environment().put("PATH", sbx.pathEnv().get("PATH"));

        var process = builder.start();
        try {
            awaitFile(readyFile);

            process.destroy();

            assertTrue(process.waitFor(8, TimeUnit.SECONDS), "Shell should exit immediately on SIGTERM");
            assertThat(sbx.trace(), containsString("CALL:rm:--force mock-sbx-sigterm-"));
        } finally {
            process.destroyForcibly();
        }
    }

    private String resolveWorkspace(String workspace) throws Exception {
        var builder = baseTask();
        if (workspace != null) {
            builder.workspace(Property.ofValue(workspace));
        }
        var task = builder.build();
        return task.resolveWorkspaceSubpath(contextFor(task));
    }

    private void assertRejectedWith(Run.RunBuilder<?, ?> builder, String expectedFragment) {
        var task = builder.build();
        var runContext = contextFor(task);

        var exception = assertThrows(IllegalArgumentException.class, () -> task.buildExecutionPlan(runContext));

        assertThat(exception.getMessage(), containsString(expectedFragment));
    }

    private RunContext contextFor(Run task) {
        return TestsUtils.mockRunContext(runContextFactory, task, Map.of());
    }

    private Run.RunBuilder<?, ?> baseTask() {
        return Run.builder()
            .id(IdUtils.create())
            .type(Run.class.getName())
            .agent(Property.ofValue("shell"))
            .command(Property.ofValue(List.of("echo", "ok")));
    }

    private Run.RunBuilder<?, ?> processTask(MockSbx sbx) {
        return baseTask()
            .taskRunner(Process.instance())
            .env(Property.ofValue(sbx.pathEnv()));
    }

    private static void awaitFile(Path file) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!Files.exists(file) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(Files.exists(file), "Mock sbx exec did not start in time");
    }

    private static void awaitTrace(MockSbx sbx, String expected) throws Exception {
        var deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        var trace = sbx.trace();
        while (!trace.contains(expected) && System.nanoTime() < deadline) {
            Thread.sleep(50);
            trace = sbx.trace();
        }
        assertThat(trace, containsString(expected));
    }

    private static class CancellationProbeDocker extends Docker {
        private CancellationProbeDocker(AtomicBoolean stopped) {
            this.type = Docker.class.getName();
            onKill(() -> stopped.set(true));
        }
    }
}
