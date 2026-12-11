package dev.jvmmcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InstallerScriptTest {

    @Test
    void missingOptionValuesProduceUsageErrors() throws IOException, InterruptedException {
        Path directory = repoRoot();
        String bash = bashExecutable();

        for (String option : new String[] {"--version", "--install-dir", "--bin-dir"}) {
            for (boolean followedByOption : new boolean[] {false, true}) {
                ProcessBuilder command =
                        followedByOption
                                ? new ProcessBuilder(bash, "install.sh", option, "--help")
                                : new ProcessBuilder(bash, "install.sh", option);
                Process process =
                        command.directory(directory.toFile()).redirectErrorStream(true).start();
                String output =
                        new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

                assertThat(process.waitFor()).as("exit code for %s", option).isEqualTo(1);
                assertThat(output).contains("Missing value for " + option).contains("--help");
            }
        }
    }

    @Test
    void unsafeInstallDirsAreRejectedWithoutDeletingFiles(@TempDir Path tempHome)
            throws IOException, InterruptedException {
        Path directory = repoRoot();
        String bash = bashExecutable();
        Path sentinel = tempHome.resolve("keep-me.txt");
        Files.writeString(sentinel, "preserve", StandardCharsets.UTF_8);

        for (List<String> args :
                List.of(
                        List.of("install.sh", "--install-dir", tempHome.toString()),
                        List.of("install.sh", "--install-dir", "/"),
                        List.of("install.sh", "--uninstall", "--install-dir", tempHome.toString()),
                        List.of("uninstall.sh", "--install-dir", tempHome.toString()),
                        List.of("uninstall.sh", "--install-dir", "/"))) {
            ProcessBuilder command = new ProcessBuilder();
            command.command().add(bash);
            command.command().addAll(args);
            command.environment().put("HOME", tempHome.toString());
            Process process =
                    command.directory(directory.toFile()).redirectErrorStream(true).start();
            String output =
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

            assertThat(process.waitFor()).as("exit code for %s", args).isEqualTo(1);
            assertThat(output).contains("Unsafe installation directory");
            assertThat(sentinel).exists().hasContent("preserve");
        }
    }

    private static Path repoRoot() {
        Path directory = Path.of(System.getProperty("user.dir"));
        if (!Files.isRegularFile(directory.resolve("install.sh"))) {
            directory = directory.getParent();
        }
        assertThat(directory.resolve("install.sh")).isRegularFile();
        return directory;
    }

    private static String bashExecutable() {
        if (System.getProperty("os.name").startsWith("Windows")) {
            return "C:\\Program Files\\Git\\bin\\bash.exe";
        }
        return "bash";
    }
}
