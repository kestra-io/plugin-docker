package io.kestra.plugin.docker.sandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Map;
import java.util.Set;

final class MockSbx {
    private static final String TEMPLATE = """
        #!/bin/sh
        set -eu
        while [ "$#" -gt 0 ]; do
          case "$1" in
            --no-input) shift ;;
            *) break ;;
          esac
        done
        subcmd="$1"; shift
        echo "CALL:$subcmd:$*" >> "@TRACE@"
        case "$subcmd" in
        @CASES@
        esac
        """;

    private final Path binDir;
    private final Path traceFile;

    private MockSbx(Path binDir, Path traceFile) {
        this.binDir = binDir;
        this.traceFile = traceFile;
    }

    /** Installs a fake {@code sbx} that traces every call; {@code cases} are shell case arms such as {@code exec) exit 42 ;;}. */
    static MockSbx install(Path tempDir, String cases) throws IOException {
        var binDir = Files.createDirectory(tempDir.resolve("mock-bin"));
        var traceFile = tempDir.resolve("sbx-trace.log");
        var executable = binDir.resolve("sbx");
        Files.writeString(
            executable,
            TEMPLATE.replace("@TRACE@", traceFile.toAbsolutePath().toString()).replace("@CASES@", cases)
        );
        Files.setPosixFilePermissions(
            executable,
            Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
        );
        return new MockSbx(binDir, traceFile);
    }

    Map<String, String> pathEnv() {
        return Map.of("PATH", binDir.toAbsolutePath() + ":" + System.getenv("PATH"));
    }

    String trace() throws IOException {
        return Files.exists(traceFile) ? Files.readString(traceFile) : "";
    }
}
