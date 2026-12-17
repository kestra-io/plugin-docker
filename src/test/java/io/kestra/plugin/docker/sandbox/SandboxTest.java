package io.kestra.plugin.docker.sandbox;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Skips the annotated test unless {@value Condition#OPT_IN_ENV_VAR}=true, {@code /dev/kvm} is
 * accessible, and {@code sbx --no-input ls} succeeds.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(SandboxTest.Condition.class)
public @interface SandboxTest {

    class Condition implements BeforeEachCallback {

        private static final String OPT_IN_ENV_VAR = "SBX_IT_TESTS";
        private static final Path KVM_DEVICE = Path.of("/dev/kvm");
        private static volatile Boolean available = null;

        @Override
        public void beforeEach(ExtensionContext context) {
            Assumptions.assumeTrue(
                "true".equalsIgnoreCase(System.getenv(OPT_IN_ENV_VAR)),
                "Skipped: set " + OPT_IN_ENV_VAR + "=true to run live Docker Sandboxes (sbx) integration tests."
            );

            if (available == null) {
                available = probe();
            }
            Assumptions.assumeTrue(available, "Skipped: /dev/kvm or sbx CLI is not available on this host.");
        }

        private static boolean probe() {
            if (!Files.isReadable(KVM_DEVICE) || !Files.isWritable(KVM_DEVICE)) {
                return false;
            }
            Process process = null;
            try {
                process = new ProcessBuilder("sbx", "--no-input", "ls")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
                return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
            } catch (Exception e) {
                return false;
            } finally {
                if (process != null && process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        }
    }
}
