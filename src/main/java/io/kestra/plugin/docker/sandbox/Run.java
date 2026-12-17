package io.kestra.plugin.docker.sandbox;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonIgnore;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.runners.TaskRunner;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.scripts.exec.AbstractExecScript;
import io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput;
import io.kestra.plugin.scripts.exec.scripts.runners.CommandsWrapper;
import io.kestra.plugin.scripts.runner.docker.Docker;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Run a command or agent inside a Docker Sandbox microVM",
    description = """
        Creates an isolated KVM microVM via Docker Sandboxes (`sbx create`), runs a command inside it (`sbx exec`), and removes the sandbox on exit (`sbx rm --force`).
        Requires a Linux host with `/dev/kvm` and the `sbx` CLI installed: configure `taskRunner` either as `io.kestra.plugin.core.runner.Process` on a KVM host or as `io.kestra.plugin.scripts.runner.docker.Docker` with `privileged: true` and a custom `containerImage` containing `sbx`.
        With the Docker runner, secrets are part of the container configuration and visible to anyone with Docker daemon access (`docker inspect`) while the container exists, and `privileged: true` is root-equivalent on the worker, so prefer the Process runner on a dedicated KVM worker when using secrets.
        One-time host setup (`sbx policy init` and `sbx login`) must be performed outside task execution; the first sandbox run on a fresh host or unpersisted container pulls the agent image (20-90s), so persist the `sbx` state directories on a volume when using containers.
        """
)
@Plugin(
    examples = {
        @Example(
            title = "Run a shell command inside a microVM using the Process task runner",
            full = true,
            code = """
                id: sbx_process_example
                namespace: company.team

                tasks:
                  - id: run_in_sandbox
                    type: io.kestra.plugin.docker.sandbox.Run
                    taskRunner:
                      type: io.kestra.plugin.core.runner.Process
                    agent: shell
                    cpus: 2
                    memory: 512m
                    command:
                      - sh
                      - -c
                      - echo "hello from sandbox" > result.txt
                    outputFiles:
                      - result.txt
                """
        ),
        @Example(
            title = "Run an AI coding agent in a microVM with secrets and input files",
            full = true,
            code = """
                id: sbx_agent_example
                namespace: company.team

                tasks:
                  - id: run_agent
                    type: io.kestra.plugin.docker.sandbox.Run
                    taskRunner:
                      type: io.kestra.plugin.core.runner.Process
                    agent: opencode
                    cpus: 2
                    memory: 2g
                    denyNetwork:
                      - 169.254.169.254/32
                    secrets:
                      openai: "{{ secret('OPENAI_API_KEY') }}"
                    inputFiles:
                      README.md: |
                        # Demo project
                        This file has a smal typo.
                    command:
                      - opencode
                      - run
                      - "Check README.md for typos."
                """
        )
    }
)
public class Run extends AbstractExecScript implements RunnableTask<ScriptOutput> {
    private static final Pattern SANDBOX_NAME_PATTERN = Pattern.compile(
        "^[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?)*$"
    );
    private static final int MAX_NAME_PREFIX_LENGTH = 50;
    private static final Set<String> RESERVED_NAMES = Set.of(
        "default", "con", "prn", "aux", "nul",
        "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
        "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    );

    @Schema(
        title = "Container image",
        description = """
            Container image used when executing with the Docker task runner; must include the `sbx` CLI.
            """
    )
    @PluginProperty(group = "execution")
    protected Property<String> containerImage;

    @Schema(
        title = "Sandbox agent or kit reference",
        description = """
            Built-in agent or kit name (such as `claude`, `codex`, `copilot`, `cursor`, `devin`, `docker-agent`, `droid`, `kiro`, `opencode`, `shell`) or sandbox kit reference. Must not start with `-`.
            """
    )
    @NotNull
    @PluginProperty(group = "main")
    private Property<String> agent;

    @Schema(
        title = "Command to execute",
        description = """
            Command and initial arguments passed to `sbx exec <sandbox> -- <command...>`, preserving the real command exit code.
            """
    )
    @NotNull
    @PluginProperty(group = "main")
    private Property<List<String>> command;

    @Schema(
        title = "Additional arguments",
        description = """
            Optional extra arguments appended after `command` inside `sbx exec`.
            """
    )
    @PluginProperty(group = "main")
    private Property<List<String>> arguments;

    @Schema(
        title = "Sandbox name",
        description = """
            Optional sandbox name prefix (2-63 ASCII letters, numbers, hyphens, or periods; `default` and Windows device names are reserved). A unique suffix is added on every run after truncating the prefix to 50 characters. The final name is logged and returned in `outputs.<taskId>.vars.sandboxName`.
            """
    )
    @PluginProperty(group = "advanced")
    private Property<String> name;

    @Schema(
        title = "Workspace directory",
        description = """
            Relative directory inside the task working directory to mount into the sandbox. Defaults to the task working directory; absolute paths and parent traversal (`..`) are rejected (path normalization does not resolve symlinks).
            `outputFiles` are always collected relative to the task working directory, so files written under a `workspace` subpath such as `repo` must be listed as `repo/<file>`.
            """
    )
    @PluginProperty(group = "source")
    private Property<String> workspace;

    @Schema(
        title = "CPU count",
        description = """
            Number of CPUs allocated to the microVM (`--cpus`). Minimum: 1.
            When omitted, `sbx` uses all host CPUs (at most 16 on Linux arm64).
            """
    )
    @PluginProperty(group = "execution")
    private Property<Integer> cpus;

    @Schema(
        title = "Memory limit",
        description = """
            Memory limit passed to `sbx create -m` (e.g., `512m`, `2g`). Minimum 512 MiB.
            When omitted, `sbx` uses 50% of host memory, clamped between 512 MiB and 32 GiB.
            """
    )
    @PluginProperty(group = "execution")
    private Property<String> memory;

    @Schema(
        title = "Denied network patterns",
        description = """
            Hostnames or CIDRs passed via `--deny-network` at sandbox creation time to narrow outbound egress for this sandbox only.
            """
    )
    @PluginProperty(group = "connection")
    private Property<List<String>> denyNetwork;

    @Schema(
        title = "Sandbox service secrets",
        description = """
            Map of `sbx` service names (e.g., `openai`, `anthropic`, `github`) to secret values, scoped to this sandbox via `sbx secret set --sandbox <name> --force` over stdin.
            """
    )
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    @EqualsAndHashCode.Exclude
    private Property<Map<String, String>> secrets;

    @Builder.Default
    @Schema(
        title = "Keep sandbox after execution",
        description = """
            When `false` (default), registers an `EXIT`/`INT`/`TERM` trap running `sbx rm --force` so normal exits, errors, and catchable termination signals do not leak VMs (uncatchable `SIGKILL` cannot run traps). Remove a kept sandbox with `sbx rm --force <sandboxName>`.
            """,
        defaultValue = "false"
    )
    @PluginProperty(group = "advanced")
    private Property<Boolean> keepSandbox = Property.ofValue(false);

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicReference<TaskRunner<?>> activeRunner = new AtomicReference<>();

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final transient AtomicBoolean killed = new AtomicBoolean(false);

    @Override
    public void kill() {
        if (!this.killed.compareAndSet(false, true)) {
            return;
        }
        var runner = this.activeRunner.get();
        try {
            if (runner != null) {
                runner.kill();
            } else {
                super.kill();
            }
        } catch (Exception e) {
            log.warn("Failed to stop the sandbox task runner on kill, the sandbox may still be running: {}", e.getMessage());
        }
    }

    @Override
    public ScriptOutput run(RunContext runContext) throws Exception {
        var plan = buildExecutionPlan(runContext);
        var commands = this.commands(runContext)
            .withInterpreter(this.getInterpreter())
            .withBeforeCommands(this.getBeforeCommands())
            .withBeforeCommandsWithOptions(true)
            .withCommands(Property.ofValue(List.of(plan.script())));

        // Explicit wildcard type: `var` infers TaskRunner<TaskRunnerDetailResult>, which cannot be tested with instanceof Docker.
        TaskRunner<?> runner = commands.getTaskRunner();
        var rContainerImage = runContext.render(this.containerImage).as(String.class).orElse("");
        if (runner instanceof Docker && rContainerImage.isBlank()) {
            throw new IllegalArgumentException(
                "The Docker task runner needs 'containerImage' set to an image with 'sbx', and 'privileged: true' on the runner. On a KVM host, use 'io.kestra.plugin.core.runner.Process' instead."
            );
        }
        runContext.logger().info("Sandbox name: {}", plan.sandboxName());

        if (!plan.secretEnv().isEmpty()) {
            commands = commands.withEnv(mergeEnv(runContext, plan.secretEnv()));
        }
        return commands.run();
    }

    @Override
    protected CommandsWrapper commands(RunContext runContext) throws IllegalVariableEvaluationException {
        var commands = super.commands(runContext);
        var runner = commands.getTaskRunner();
        this.activeRunner.set(runner);
        // The deprecated docker path rebuilds the runner on every call and would drop this override.
        return commands.withTaskRunner(runner).withDockerOptions(null);
    }

    ExecutionPlan buildExecutionPlan(RunContext runContext) throws IllegalVariableEvaluationException {
        var rAgent = renderAgent(runContext);
        var rCommand = renderCommand(runContext);
        var rName = resolveSandboxName(runContext);
        var rWorkspace = resolveWorkspaceSubpath(runContext);
        var rCpus = renderCpus(runContext);
        var rMemory = renderMemory(runContext);
        var rDenyNetwork = renderDenyNetwork(runContext);
        var rSecrets = renderSecrets(runContext);
        var rKeepSandbox = shouldKeepSandbox(runContext);

        var script = SandboxScript.build(
            new SandboxScript.Spec(
                rName, rAgent, rWorkspace, rCpus, rMemory, rDenyNetwork, rSecrets, rCommand, rKeepSandbox
            )
        );
        return new ExecutionPlan(script.script(), script.secretEnv(), rName);
    }

    String resolveSandboxName(RunContext runContext) throws IllegalVariableEvaluationException {
        if (this.name == null) {
            return generateSandboxName();
        }
        var rName = runContext.render(this.name).as(String.class).map(String::strip).orElse("");
        return rName.isEmpty() ? generateSandboxName() : scopeToRun(validateSandboxName(rName));
    }

    String resolveWorkspaceSubpath(RunContext runContext) throws IllegalVariableEvaluationException {
        if (this.workspace == null) {
            return ".";
        }
        var rWorkspace = runContext.render(this.workspace).as(String.class).map(String::strip).orElse("");
        if (rWorkspace.isEmpty()) {
            return ".";
        }
        var candidate = Path.of(rWorkspace);
        if (candidate.isAbsolute()) {
            throw new IllegalArgumentException("The 'workspace' property must be a relative path inside the task working directory, for example 'repo'.");
        }
        var workingDir = runContext.workingDir().path().toAbsolutePath().normalize();
        var resolved = workingDir.resolve(candidate).normalize();
        if (!resolved.startsWith(workingDir)) {
            throw new IllegalArgumentException("The 'workspace' property must stay inside the task working directory. Remove any '..' segments.");
        }
        var relative = workingDir.relativize(resolved).toString();
        return relative.isEmpty() ? "." : relative;
    }

    static String validateSandboxName(String candidate) {
        var length = candidate == null ? 0 : candidate.length();
        if (length < 2 || length > 63) {
            throw new IllegalArgumentException(
                "The sandbox name must be 2 to 63 characters long but has %d. Shorten it or omit 'name' to generate one.".formatted(length)
            );
        }
        if (RESERVED_NAMES.contains(candidate.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException(
                "The sandbox name '%s' is reserved. Choose another name or omit 'name' to generate one.".formatted(candidate)
            );
        }
        if (!SANDBOX_NAME_PATTERN.matcher(candidate).matches()) {
            throw new IllegalArgumentException(
                "The sandbox name '%s' must use ASCII letters, digits, hyphens, or periods, with each dot-separated part starting and ending with a letter or digit. Choose another name or omit 'name' to generate one."
                    .formatted(candidate)
            );
        }
        return candidate;
    }

    // A per-run suffix guarantees cleanup never touches another execution's sandbox or secrets.
    private static String scopeToRun(String name) {
        var prefix = name.substring(0, Math.min(name.length(), MAX_NAME_PREFIX_LENGTH));
        while (prefix.endsWith("-") || prefix.endsWith(".")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String generateSandboxName() {
        return "kestra-" + UUID.randomUUID();
    }

    private String renderAgent(RunContext runContext) throws IllegalVariableEvaluationException {
        var rAgent = runContext.render(this.agent).as(String.class)
            .map(String::strip)
            .filter(value -> !value.isBlank())
            .orElseThrow(
                () -> new IllegalArgumentException(
                    "The 'agent' property must not be blank. Set a built-in agent such as 'shell' or a sandbox kit reference."
                )
            );
        // A leading '-' would be parsed by sbx as a flag instead of the agent name.
        if (rAgent.startsWith("-")) {
            throw new IllegalArgumentException("The 'agent' property must not start with '-'. Set an agent name such as 'shell'.");
        }
        return rAgent;
    }

    private List<String> renderCommand(RunContext runContext) throws IllegalVariableEvaluationException {
        var rCommand = runContext.render(this.command).asList(String.class);
        if (rCommand == null || rCommand.isEmpty() || rCommand.getFirst() == null || rCommand.getFirst().isBlank()) {
            throw new IllegalArgumentException("The 'command' property must contain at least one non-blank element, for example ['echo', 'hello'].");
        }
        var fullCommand = new ArrayList<>(rCommand);
        if (this.arguments != null) {
            var rArguments = runContext.render(this.arguments).asList(String.class);
            if (rArguments != null) {
                fullCommand.addAll(rArguments);
            }
        }
        for (var argument : fullCommand) {
            if (argument == null) {
                throw new IllegalArgumentException("Entries of the 'command' and 'arguments' properties must not be null. Remove the empty entry.");
            }
        }
        return fullCommand;
    }

    private Integer renderCpus(RunContext runContext) throws IllegalVariableEvaluationException {
        if (this.cpus == null) {
            return null;
        }
        var rCpus = runContext.render(this.cpus).as(Integer.class).orElse(null);
        if (rCpus != null && rCpus < 1) {
            throw new IllegalArgumentException("The 'cpus' property must be at least 1. Remove it to let sbx use all host CPUs.");
        }
        return rCpus;
    }

    private String renderMemory(RunContext runContext) throws IllegalVariableEvaluationException {
        if (this.memory == null) {
            return null;
        }
        var rMemory = runContext.render(this.memory).as(String.class).map(String::strip).orElse(null);
        if (rMemory != null && rMemory.isBlank()) {
            throw new IllegalArgumentException("The 'memory' property must not be blank when set. Use a value such as '512m' or '2g'.");
        }
        if (rMemory != null && rMemory.startsWith("-")) {
            throw new IllegalArgumentException("The 'memory' property must not start with '-'. Use a value such as '512m' or '2g'.");
        }
        return rMemory;
    }

    private List<String> renderDenyNetwork(RunContext runContext) throws IllegalVariableEvaluationException {
        if (this.denyNetwork == null) {
            return List.of();
        }
        var rDenyNetwork = runContext.render(this.denyNetwork).asList(String.class);
        if (rDenyNetwork == null) {
            return List.of();
        }
        var patterns = new ArrayList<String>(rDenyNetwork.size());
        for (var pattern : rDenyNetwork) {
            if (pattern == null || pattern.isBlank()) {
                throw new IllegalArgumentException("Entries of the 'denyNetwork' property must not be blank. Use a hostname or CIDR such as '10.0.0.0/8'.");
            }
            var trimmed = pattern.strip();
            if (trimmed.startsWith("-")) {
                throw new IllegalArgumentException("Entries of the 'denyNetwork' property must not start with '-'. Use a hostname or CIDR such as '10.0.0.0/8'.");
            }
            patterns.add(trimmed);
        }
        return patterns;
    }

    private Map<String, String> renderSecrets(RunContext runContext) throws IllegalVariableEvaluationException {
        if (this.secrets == null) {
            return Map.of();
        }
        var rSecrets = runContext.render(this.secrets).asMap(String.class, String.class);
        if (rSecrets == null) {
            return Map.of();
        }
        var sorted = new TreeMap<String, String>();
        for (var entry : rSecrets.entrySet()) {
            var service = entry.getKey();
            var value = entry.getValue();
            if (service == null || service.isBlank()) {
                throw new IllegalArgumentException("Each key of the 'secrets' property must be a non-blank sbx service name such as 'openai' or 'anthropic'.");
            }
            var trimmedService = service.strip();
            if (trimmedService.startsWith("-")) {
                throw new IllegalArgumentException("Keys of the 'secrets' property must not start with '-'. Use a service name such as 'openai'.");
            }
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(
                    "The secret value for service '%s' must not be blank. Check that the secret it references is defined.".formatted(trimmedService)
                );
            }
            if (sorted.put(trimmedService, value) != null) {
                throw new IllegalArgumentException(
                    "The service '%s' appears more than once in the 'secrets' property. Keep a single entry per service.".formatted(trimmedService)
                );
            }
        }
        return sorted;
    }

    private boolean shouldKeepSandbox(RunContext runContext) throws IllegalVariableEvaluationException {
        return this.keepSandbox != null
            && Boolean.TRUE.equals(runContext.render(this.keepSandbox).as(Boolean.class).orElse(false));
    }

    private Map<String, String> mergeEnv(RunContext runContext, Map<String, String> secretEnv) throws IllegalVariableEvaluationException {
        var merged = new LinkedHashMap<String, String>();
        if (this.getEnv() != null) {
            var rEnv = runContext.render(this.getEnv()).asMap(String.class, String.class);
            if (rEnv != null) {
                merged.putAll(rEnv);
            }
        }
        merged.putAll(secretEnv);
        return merged;
    }

    record ExecutionPlan(String script, Map<String, String> secretEnv, String sandboxName) {
    }
}
