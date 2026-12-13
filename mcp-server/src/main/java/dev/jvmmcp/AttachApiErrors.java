package dev.jvmmcp;

/**
 * Shared CLI diagnostic for a missing JVM Attach API.
 *
 * <p>{@code NoClassDefFoundError} for {@code com/sun/tools/attach/VirtualMachine} is a {@link
 * LinkageError}, not an {@link Exception}, so it escapes {@code catch (Exception e)} blocks and
 * crashes a command with a stack trace. It surfaces when the {@code jdk.attach} module is absent,
 * for example when jvm-mcp runs on a bare JRE.
 */
final class AttachApiErrors {

    private AttachApiErrors() {}

    /** Prints a friendly diagnostic to {@code System.err} and returns exit code {@code 1}. */
    static int reportUnavailable(LinkageError e) {
        System.err.println(
                "[jvm-mcp] Error: JVM Attach API unavailable (jdk.attach module missing): "
                        + e.getMessage());
        System.err.println(
                "[jvm-mcp] Run jvm-mcp on a full JDK (Java Development Kit), not a bare JRE.");
        return 1;
    }
}
