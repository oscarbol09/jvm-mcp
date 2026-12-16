package dev.jvmmcp.core.attach;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.tools.attach.AttachNotSupportedException;
import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;
import dev.jvmmcp.core.model.Framework;
import dev.jvmmcp.core.model.JvmProcess;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("JVM Attach Service")
class JvmAttachServiceTest {

    private JvmAttachService attachService;

    @Mock private VirtualMachine mockVm;

    @BeforeEach
    void setUp() {
        attachService = new JvmAttachService();
    }

    @Nested
    @DisplayName("When discovering running JVMs")
    class DiscoveringJvms {

        @Test
        @DisplayName(
                "listJvms should find active JVM processes including the current test runner"
                        + " process")
        void shouldListRunningJvmsIncludingSelf() {
            List<JvmProcess> jvms = attachService.listJvms();

            assertThat(jvms).isNotNull();
            assertThat(jvms).isNotEmpty();

            long currentPid = ProcessHandle.current().pid();
            Optional<JvmProcess> self =
                    jvms.stream().filter(jvm -> jvm.pid() == currentPid).findFirst();

            assertThat(self).as("listJvms() must discover the test runner JVM itself").isPresent();
            assertThat(self.orElseThrow().javaVersion())
                    .isEqualTo(System.getProperty("java.version"));
        }

        @Test
        @DisplayName("listJvms should safely ignore non-numeric PIDs without throwing exceptions")
        void shouldIgnoreNonNumericPids() {
            com.sun.tools.attach.VirtualMachineDescriptor mockDesc =
                    org.mockito.Mockito.mock(com.sun.tools.attach.VirtualMachineDescriptor.class);
            org.mockito.Mockito.when(mockDesc.id()).thenReturn("not-a-number");

            try (org.mockito.MockedStatic<VirtualMachine> vmStatic =
                    org.mockito.Mockito.mockStatic(VirtualMachine.class)) {
                vmStatic.when(VirtualMachine::list).thenReturn(java.util.List.of(mockDesc));
                List<JvmProcess> jvms = attachService.listJvms();
                assertThat(jvms).isEmpty();
            }
        }

        @Test
        @DisplayName("should mark JVM as not attachable when owned by a different user")
        void shouldMarkCrossUserJvmAsNotAttachable() {
            long currentPid = 1000L;
            long targetPid = 99999L;

            ProcessHandle currentProcess = mock(ProcessHandle.class);
            ProcessHandle.Info currentInfo = mock(ProcessHandle.Info.class);

            when(currentProcess.pid()).thenReturn(currentPid);
            when(currentProcess.info()).thenReturn(currentInfo);
            when(currentInfo.user()).thenReturn(Optional.of("alice"));

            ProcessHandle targetProcess = mock(ProcessHandle.class);
            ProcessHandle.Info targetInfo = mock(ProcessHandle.Info.class);

            when(targetProcess.isAlive()).thenReturn(true);
            when(targetProcess.info()).thenReturn(targetInfo);
            when(targetInfo.user()).thenReturn(Optional.of("bob"));

            JvmAttachService service =
                    new JvmAttachService(
                            pid -> pid == targetPid ? Optional.of(targetProcess) : Optional.empty(),
                            () -> currentProcess);

            VirtualMachineDescriptor descriptor = mock(VirtualMachineDescriptor.class);
            when(descriptor.id()).thenReturn(String.valueOf(targetPid));
            when(descriptor.displayName()).thenReturn("org.example.Application");

            try (MockedStatic<VirtualMachine> vmStatic = mockStatic(VirtualMachine.class)) {
                vmStatic.when(VirtualMachine::list).thenReturn(List.of(descriptor));

                List<JvmProcess> jvms = service.listJvms();

                assertThat(jvms).hasSize(1);
                assertThat(jvms.get(0).pid()).isEqualTo(targetPid);
                assertThat(jvms.get(0).isAttachable()).isFalse();
            }
        }

        @Test
        @ResourceLock("os.name")
        @DisplayName("listJvms falls back cleanly when resolving /proc/<pid>/cwd fails on Linux")
        void shouldFallbackWhenResolveWorkingDirectoryFailsOnLinux() {
            String originalOsName = System.getProperty("os.name");
            System.setProperty("os.name", "Linux");
            try {
                long currentPid = 1000L;
                long targetPid = 99999L;

                ProcessHandle currentProcess = mock(ProcessHandle.class);
                when(currentProcess.pid()).thenReturn(currentPid);

                JvmAttachService service =
                        new JvmAttachService(pid -> Optional.empty(), () -> currentProcess);

                VirtualMachineDescriptor descriptor = mock(VirtualMachineDescriptor.class);
                when(descriptor.id()).thenReturn(String.valueOf(targetPid));
                when(descriptor.displayName()).thenReturn("com.example.Application");

                try (MockedStatic<VirtualMachine> vmStatic = mockStatic(VirtualMachine.class);
                        MockedStatic<Files> filesStatic = mockStatic(Files.class)) {
                    vmStatic.when(VirtualMachine::list).thenReturn(List.of(descriptor));
                    filesStatic
                            .when(
                                    () ->
                                            Files.isDirectory(
                                                    org.mockito.ArgumentMatchers.any(Path.class)))
                            .thenThrow(new SecurityException("denied"));

                    List<JvmProcess> jvms = service.listJvms();

                    assertThat(jvms).hasSize(1);
                    assertThat(jvms.get(0).pid()).isEqualTo(targetPid);
                    assertThat(jvms.get(0).framework()).isEqualTo(Framework.PLAIN_JAVA);
                }
            } finally {
                if (originalOsName == null) {
                    System.clearProperty("os.name");
                } else {
                    System.setProperty("os.name", originalOsName);
                }
            }
        }

        @Test
        @DisplayName("should infer a non-self JVM version from its Java executable path")
        void shouldInferNonSelfJavaVersion() {
            long currentPid = 1000L;
            long targetPid = 99999L;

            ProcessHandle currentProcess = mock(ProcessHandle.class);
            ProcessHandle.Info currentInfo = mock(ProcessHandle.Info.class);
            when(currentProcess.pid()).thenReturn(currentPid);
            when(currentProcess.info()).thenReturn(currentInfo);
            when(currentInfo.user()).thenReturn(Optional.of("alice"));

            ProcessHandle targetProcess = mock(ProcessHandle.class);
            ProcessHandle.Info targetInfo = mock(ProcessHandle.Info.class);
            when(targetProcess.isAlive()).thenReturn(true);
            when(targetProcess.info()).thenReturn(targetInfo);
            when(targetInfo.user()).thenReturn(Optional.of("alice"));
            when(targetInfo.command()).thenReturn(Optional.of("/opt/jdk-17.0.10/bin/java"));

            JvmAttachService service =
                    new JvmAttachService(
                            pid -> pid == targetPid ? Optional.of(targetProcess) : Optional.empty(),
                            () -> currentProcess);
            VirtualMachineDescriptor descriptor = mock(VirtualMachineDescriptor.class);
            when(descriptor.id()).thenReturn(String.valueOf(targetPid));
            when(descriptor.displayName()).thenReturn("org.example.Application");

            try (MockedStatic<VirtualMachine> vmStatic = mockStatic(VirtualMachine.class)) {
                vmStatic.when(VirtualMachine::list).thenReturn(List.of(descriptor));

                List<JvmProcess> jvms = service.listJvms();

                assertThat(jvms)
                        .singleElement()
                        .extracting(JvmProcess::javaVersion)
                        .isEqualTo("17.0.10");
            }
        }
    }

    @Nested
    @DisplayName("When attaching to a JVM")
    class AttachingToJvms {

        @Test
        @DisplayName(
                "should successfully return AttachResult containing a VirtualMachine on valid PID")
        void shouldAttachSuccessfully() {
            JvmAttachService service =
                    new JvmAttachService(
                            ProcessHandle::of,
                            ProcessHandle::current,
                            pid -> "888888".equals(pid) ? mockVm : null,
                            JvmAttachService.DEFAULT_ATTACH_TIMEOUT);
            AttachResult result = service.attach("888888");
            assertThat(result.isSuccessful()).isTrue();
            assertThat(result.virtualMachine()).contains(mockVm);
        }

        @Test
        @DisplayName(
                "should time out when attach hangs and detach late VirtualMachine on completion")
        void shouldTimeOutWhenAttachHangsAndDetachLateVm() throws Exception {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch detached = new CountDownLatch(1);
            doAnswer(
                            invocation -> {
                                detached.countDown();
                                return null;
                            })
                    .when(mockVm)
                    .detach();

            JvmAttachService service =
                    new JvmAttachService(
                            pid -> Optional.empty(),
                            ProcessHandle::current,
                            pid -> {
                                started.countDown();
                                while (true) {
                                    try {
                                        release.await();
                                        break;
                                    } catch (InterruptedException ignored) {
                                        // Simulate an uninterruptible native attach call.
                                    }
                                }
                                return mockVm;
                            },
                            Duration.ofMillis(100));

            try {
                AttachResult result = service.attach("888888");

                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(result.isSuccessful()).isFalse();
                assertThat(result.status()).isEqualTo(AttachStatus.GENERIC_ERROR);
                assertThat(result.message()).contains("Timed out");
                verify(mockVm, never()).detach();

                release.countDown();
                assertThat(detached.await(5, TimeUnit.SECONDS)).isTrue();
                verify(mockVm).detach();
            } finally {
                release.countDown();
            }
        }

        @Test
        @DisplayName(
                "should restore interrupt flag and detach late VirtualMachine when interrupted")
        void shouldDetachLateVmWhenInterruptedEvenIfDetachFails() throws Exception {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch detached = new CountDownLatch(1);
            doAnswer(
                            invocation -> {
                                detached.countDown();
                                throw new IOException("late detach failed");
                            })
                    .when(mockVm)
                    .detach();

            JvmAttachService service =
                    new JvmAttachService(
                            pid -> Optional.empty(),
                            ProcessHandle::current,
                            pid -> {
                                started.countDown();
                                while (true) {
                                    try {
                                        release.await();
                                        break;
                                    } catch (InterruptedException ignored) {
                                        // Simulate an uninterruptible native attach call.
                                    }
                                }
                                return mockVm;
                            },
                            Duration.ofSeconds(10));

            CompletableFuture<AttachResult> resultFuture = new CompletableFuture<>();
            CompletableFuture<Boolean> interruptedFuture = new CompletableFuture<>();
            Thread caller =
                    Thread.ofVirtual()
                            .start(
                                    () -> {
                                        try {
                                            resultFuture.complete(service.attach("888888"));
                                        } finally {
                                            interruptedFuture.complete(
                                                    Thread.currentThread().isInterrupted());
                                        }
                                    });

            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                caller.interrupt();

                AttachResult result = resultFuture.get(5, TimeUnit.SECONDS);
                assertThat(result.isSuccessful()).isFalse();
                assertThat(result.status()).isEqualTo(AttachStatus.GENERIC_ERROR);
                assertThat(result.message()).contains("Interrupted");
                assertThat(interruptedFuture.get(5, TimeUnit.SECONDS)).isTrue();
                verify(mockVm, never()).detach();

                release.countDown();
                assertThat(detached.await(5, TimeUnit.SECONDS)).isTrue();
                verify(mockVm).detach();
            } finally {
                release.countDown();
                caller.interrupt();
                caller.join(5000);
            }
        }

        @Test
        @DisplayName("should map checked exceptions thrown by AttachFunction")
        void shouldMapExceptionsFromAttachFunction() {
            JvmAttachService service =
                    new JvmAttachService(
                            pid -> Optional.empty(),
                            ProcessHandle::current,
                            pid -> {
                                throw new AttachNotSupportedException(
                                        "Different container namespace");
                            },
                            Duration.ofSeconds(1));

            AttachResult result = service.attach("888888");
            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.status()).isEqualTo(AttachStatus.UNSUPPORTED_NAMESPACE);
        }

        @Test
        @DisplayName(
                "should reject cross-user attachment when target process user differs from current"
                        + " user")
        void shouldRejectCrossUserAttachmentWhenTargetUserDiffers() {
            ProcessHandle targetProcess = mock(ProcessHandle.class);
            ProcessHandle.Info targetInfo = mock(ProcessHandle.Info.class);
            org.mockito.Mockito.when(targetProcess.isAlive()).thenReturn(true);
            org.mockito.Mockito.when(targetProcess.info()).thenReturn(targetInfo);
            org.mockito.Mockito.when(targetInfo.user())
                    .thenReturn(java.util.Optional.of("other-user"));

            ProcessHandle currentProcess = mock(ProcessHandle.class);
            ProcessHandle.Info currentInfo = mock(ProcessHandle.Info.class);
            org.mockito.Mockito.when(currentProcess.pid()).thenReturn(1000L);
            org.mockito.Mockito.when(currentProcess.info()).thenReturn(currentInfo);
            org.mockito.Mockito.when(currentInfo.user())
                    .thenReturn(java.util.Optional.of("current-user"));

            JvmAttachService service =
                    new JvmAttachService(
                            pid ->
                                    pid == 99999L
                                            ? java.util.Optional.of(targetProcess)
                                            : java.util.Optional.empty(),
                            () -> currentProcess);

            AttachResult result = service.attach("99999");

            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.status()).isEqualTo(AttachStatus.PERMISSION_DENIED);
            assertThat(result.message())
                    .contains(
                            "Target JVM process is owned by a different user (other-user)."
                                    + " Cross-user attachment is prohibited.");
        }

        @Test
        @DisplayName("should return PROCESS_NOT_FOUND when target process is not alive")
        void shouldReturnProcessNotFoundWhenTargetProcessIsNotAlive() {
            ProcessHandle deadProcess = mock(ProcessHandle.class);
            org.mockito.Mockito.when(deadProcess.isAlive()).thenReturn(false);

            ProcessHandle currentProcess = mock(ProcessHandle.class);
            org.mockito.Mockito.when(currentProcess.pid()).thenReturn(1000L);

            JvmAttachService service =
                    new JvmAttachService(
                            pid ->
                                    pid == 99999L
                                            ? java.util.Optional.of(deadProcess)
                                            : java.util.Optional.empty(),
                            () -> currentProcess);

            AttachResult result = service.attach("99999");

            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.status()).isEqualTo(AttachStatus.PROCESS_NOT_FOUND);
        }

        @Test
        @DisplayName("should evaluate isCrossUser policy deterministically across all permutations")
        void testIsCrossUserPolicy() {
            java.util.Optional<String> userA = java.util.Optional.of("alice");
            java.util.Optional<String> userB = java.util.Optional.of("bob");
            java.util.Optional<String> sameA = java.util.Optional.of("alice");
            java.util.Optional<String> empty = java.util.Optional.empty();

            assertThat(JvmAttachService.isCrossUser(userA, userB)).isTrue();
            assertThat(JvmAttachService.isCrossUser(userA, sameA)).isFalse();
            assertThat(JvmAttachService.isCrossUser(userA, empty)).isFalse();
            assertThat(JvmAttachService.isCrossUser(empty, userB)).isFalse();
            assertThat(JvmAttachService.isCrossUser(empty, empty)).isFalse();
        }

        @ParameterizedTest
        @ValueSource(
                strings = {
                    "Windows 10",
                    "Windows 11",
                    "Windows Server 2022",
                    "Linux",
                    "Mac OS X",
                    "Darwin"
                })
        @ResourceLock("java.lang.System.properties")
        @DisplayName("should ignore account name casing only on Windows")
        void shouldCompareUsersAccordingToPlatform(String osName) {
            String originalOsName = System.getProperty("os.name");
            try {
                System.setProperty("os.name", osName);
                var current = java.util.Optional.of("DOMAIN\\Alice");
                var sameAccount = java.util.Optional.of("domain\\alice");
                var differentUser = java.util.Optional.of("DOMAIN\\Bob");
                var differentDomain = java.util.Optional.of("OTHER\\Alice");

                assertThat(JvmAttachService.isCrossUser(current, sameAccount))
                        .isEqualTo(!osName.startsWith("Windows"));
                assertThat(JvmAttachService.isCrossUser(current, differentUser)).isTrue();
                assertThat(JvmAttachService.isCrossUser(current, differentDomain)).isTrue();
            } finally {
                if (originalOsName == null) {
                    System.clearProperty("os.name");
                } else {
                    System.setProperty("os.name", originalOsName);
                }
            }
        }

        @Test
        @DisplayName(
                "should handle non-existent PIDs gracefully and return PROCESS_NOT_FOUND or"
                        + " GENERIC_ERROR status")
        void shouldHandleNonExistentPidGracefully() {
            String nonExistentPid = "999999999";
            AttachResult result = attachService.attach(nonExistentPid);

            assertThat(result).isNotNull();
            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.status())
                    .isIn(AttachStatus.PROCESS_NOT_FOUND, AttachStatus.GENERIC_ERROR);
        }

        @Test
        @DisplayName("should handle null or blank PIDs gracefully returning GENERIC_ERROR status")
        void shouldHandleBlankPidGracefully() {
            AttachResult nullResult = attachService.attach(null);
            assertThat(nullResult.isSuccessful()).isFalse();
            assertThat(nullResult.status()).isEqualTo(AttachStatus.GENERIC_ERROR);

            AttachResult blankResult = attachService.attach("   ");
            assertThat(blankResult.isSuccessful()).isFalse();
            assertThat(blankResult.status()).isEqualTo(AttachStatus.GENERIC_ERROR);
        }

        @Test
        @DisplayName("should reject negative or zero PIDs explicitly")
        void shouldRejectNegativeOrZeroPids() {
            AttachResult negativeResult = attachService.attach("-5");
            assertThat(negativeResult.isSuccessful()).isFalse();
            assertThat(negativeResult.status()).isEqualTo(AttachStatus.GENERIC_ERROR);
            assertThat(negativeResult.message()).contains("PID must be a positive number");

            AttachResult zeroResult = attachService.attach("0");
            assertThat(zeroResult.isSuccessful()).isFalse();
            assertThat(zeroResult.status()).isEqualTo(AttachStatus.GENERIC_ERROR);
            assertThat(zeroResult.message()).contains("PID must be a positive number");
        }

        @Test
        @DisplayName("should reject non-numeric PIDs explicitly")
        void shouldRejectNonNumericPids() {
            AttachResult nonNumeric = attachService.attach("abc-not-a-pid");
            assertThat(nonNumeric.isSuccessful()).isFalse();
            assertThat(nonNumeric.status()).isEqualTo(AttachStatus.GENERIC_ERROR);
            assertThat(nonNumeric.message()).contains("PID must be numeric");
        }

        @Test
        @DisplayName("should handle self PID attachment via local self-inspection")
        void shouldHandleSelfAttachment() {
            long currentPid = ProcessHandle.current().pid();
            AttachResult selfResult = attachService.attach(String.valueOf(currentPid));
            assertThat(selfResult.status()).isEqualTo(AttachStatus.SUCCESS);
            assertThat(selfResult.isSuccessful()).isTrue();
            assertThat(selfResult.virtualMachine()).isEmpty();
            assertThat(selfResult.message()).contains("current process");
        }
    }

    @Nested
    @DisplayName("When mapping and handling exceptions")
    class ExceptionMapping {

        @Test
        @DisplayName(
                "categorizes AttachNotSupportedException and IOException into domain-specific"
                        + " AttachStatus")
        void shouldMapAllAttachExceptions() {
            AttachResult nsResult =
                    attachService.mapAttachException(
                            "100",
                            new AttachNotSupportedException("Different container namespace"));
            assertThat(nsResult.status()).isEqualTo(AttachStatus.UNSUPPORTED_NAMESPACE);

            AttachResult genAttachResult =
                    attachService.mapAttachException(
                            "101",
                            new AttachNotSupportedException("Target JVM refuses connection"));
            assertThat(genAttachResult.status()).isEqualTo(AttachStatus.GENERIC_ERROR);

            AttachResult permResult =
                    attachService.mapAttachException("102", new IOException("Permission denied"));
            assertThat(permResult.status()).isEqualTo(AttachStatus.PERMISSION_DENIED);

            AttachResult notFoundResult =
                    attachService.mapAttachException("103", new IOException("No such process"));
            assertThat(notFoundResult.status()).isEqualTo(AttachStatus.PROCESS_NOT_FOUND);

            AttachResult unexpectedResult =
                    attachService.mapAttachException(
                            "105", new RuntimeException("Unexpected panic"));
            assertThat(unexpectedResult.status()).isEqualTo(AttachStatus.GENERIC_ERROR);
        }

        @Test
        @ResourceLock("java.util.Locale")
        void shouldHandleTurkishLocale() {
            Locale original = Locale.getDefault();

            try {
                Locale.setDefault(Locale.forLanguageTag("tr-TR"));

                AttachResult permResult =
                        attachService.mapAttachException("102", new IOException("ACCESS DENIED"));
                assertThat(permResult.status()).isEqualTo(AttachStatus.PERMISSION_DENIED);

            } finally {
                Locale.setDefault(original);
            }
        }
    }

    @Nested
    @DisplayName("When detaching and extracting metadata")
    class UtilityFunctions {

        @Test
        @DisplayName("detach handles null VMs and suppresses IOExceptions gracefully")
        void shouldHandleDetachGracefully() throws Exception {
            attachService.detach(null);

            attachService.detach(mockVm);
            verify(mockVm).detach();

            doThrow(new IOException("Detach failure")).when(mockVm).detach();
            attachService.detach(mockVm); // Should not throw
        }

        @Test
        @DisplayName(
                "extractMainClass strips jar paths and identifies true main classes accurately")
        void shouldExtractMainClassAccurately() {
            assertThat(attachService.extractMainClass("-jar target/demo.jar"))
                    .isEqualTo("demo.jar");
            assertThat(attachService.extractMainClass("-jar C:\\apps\\demo.jar"))
                    .isEqualTo("demo.jar");
            assertThat(
                            attachService.extractMainClass(
                                    "org.example.Application --spring.profiles.active=dev"))
                    .isEqualTo("org.example.Application");
        }

        @ParameterizedTest
        @CsvSource({
            "java -Xmx512m -jar /opt/demo.jar, demo.jar",
            "-Dfoo=bar -jar demo.jar, demo.jar",
            "java -m my.mod/com.Main, my.mod/com.Main",
            "-Dfoo=bar --module my.mod/com.Main, my.mod/com.Main",
            "/opt/jdk/bin/java -p mods --module=my.mod/com.Main, my.mod/com.Main",
            "java --module-path \"my modules\" -m my.mod/com.Main, my.mod/com.Main",
            "java.exe -cp \"lib one;lib two\" com.example.App -jar other.jar, com.example.App",
            "java -classpath app.jar -Dname=\"My App\" com.example.App, com.example.App",
            "\"C:\\Program Files\\Java\\bin\\java.exe\" -jar \"C:\\My App\\demo.jar\", demo.jar",
            "java -Xmx512m -cp libs, Unknown",
            "java -jar, Unknown"
        })
        void shouldSkipLauncherAndJvmOptions(String displayName, String expected) {
            assertThat(attachService.extractMainClass(displayName)).isEqualTo(expected);
        }

        @Test
        @DisplayName("extractMainClass ignores JAR references in program arguments")
        void shouldIgnoreJarReferencesInProgramArguments() {
            assertThat(attachService.extractMainClass("com.acme.Main --lib=/opt/lib/a.jar x"))
                    .isEqualTo("com.acme.Main");
            assertThat(
                            attachService.extractMainClass(
                                    "com.acme.Main"
                                            + " --spring.config.additional-location=file:/conf.jar x"))
                    .isEqualTo("com.acme.Main");
        }

        @Test
        @DisplayName("extractMainClass supports quoted JAR launch paths")
        void shouldExtractQuotedJarLaunchPath() {
            assertThat(
                            attachService.extractMainClass(
                                    "-jar \"C:\\Program Files\\My App\\app.jar\" --port 8080"))
                    .isEqualTo("app.jar");
        }

        @Test
        @DisplayName(
                "extractMainClass reports the module/Main descriptor of a modular launch, not the"
                        + " flag")
        void shouldExtractMainClassOfModularLaunch() {
            assertThat(attachService.extractMainClass("-m my.module/com.foo.Main"))
                    .isEqualTo("my.module/com.foo.Main");
            assertThat(
                            attachService.extractMainClass(
                                    "--module my.module/com.foo.Main --port 8080"))
                    .isEqualTo("my.module/com.foo.Main");
            assertThat(attachService.extractMainClass("--module=my.module/com.foo.Main"))
                    .isEqualTo("my.module/com.foo.Main");
            assertThat(attachService.extractMainClass("-m my.module")).isEqualTo("my.module");
        }

        @ParameterizedTest
        @CsvSource({
            "/usr/lib/jvm/java-21-openjdk-amd64/bin/java, 21",
            "C:\\Program Files\\Java\\jdk-21.0.12\\bin\\java.exe, 21.0.12",
            "/opt/jre1.8.0_382/bin/java, 1.8.0_382",
            "/opt/jdk-21.0.12.101-hotspot/bin/java, 21.0.12.101",
            "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java, 21",
            "/Library/Java/JavaVirtualMachines/corretto-17.0.10.jdk/Contents/Home/bin/java,"
                    + " 17.0.10",
            "/Users/dev/.sdkman/candidates/java/21.0.2-tem/bin/java, 21.0.2",
            "/Users/dev/.sdkman/candidates/java/17.0.10-amzn/bin/java, 17.0.10",
            "/Users/dev/.asdf/installs/java/adoptopenjdk-21.0.2/bin/java, 21.0.2",
            "/Users/dev/.asdf/installs/java/corretto-21.0.2/bin/java, 21.0.2"
        })
        @DisplayName("should infer versions from common Java installation paths")
        void shouldInferVersionFromJavaHomePath(String command, String expectedVersion) {
            assertThat(attachService.inferJavaVersion(Optional.of(command)))
                    .isEqualTo(expectedVersion);
        }

        @ParameterizedTest
        @ValueSource(
                strings = {
                    "java",
                    "/opt/tools/java-wrapper/bin/java",
                    "/opt/java-17-wrapper/bin/java",
                    "/opt/jdk-21-custom/bin/java",
                    "/Library/Java/JavaVirtualMachines/custom-tool.jdk/Contents/Home/bin/java",
                    "/Users/dev/.sdkman/candidates/java/mybuild/bin/java",
                    "/Users/dev/.asdf/installs/java/nightly/bin/java",
                    ""
                })
        @DisplayName(
                "should retain unknown when the executable path is not a reliable version signal")
        void shouldRetainUnknownWhenVersionCannotBeInferred(String command) {
            assertThat(attachService.inferJavaVersion(Optional.of(command))).isEqualTo("unknown");
        }

        @Test
        @DisplayName("should retain unknown when the executable path is unavailable")
        void shouldRetainUnknownWhenCommandIsUnavailable() {
            assertThat(attachService.inferJavaVersion(Optional.empty())).isEqualTo("unknown");
        }
    }

    @Nested
    @DisplayName("When attaching to the current process")
    class AttachingToSelf {

        @Test
        @DisplayName(
                "attach should succeed via local self-inspection without invoking the Attach API")
        void shouldReturnSelfAttachResultForCurrentPid() {
            String currentPid = String.valueOf(ProcessHandle.current().pid());

            AttachResult result = attachService.attach(currentPid);

            assertThat(result.isSuccessful()).isTrue();
            assertThat(result.pid()).isEqualTo(currentPid);
            assertThat(result.virtualMachine()).isEmpty();
        }

        @Test
        @DisplayName("attach should still use the Attach API for other processes")
        void shouldUseAttachApiForOtherPids() {
            VirtualMachine targetVm = mock(VirtualMachine.class);
            JvmAttachService service =
                    new JvmAttachService(
                            ProcessHandle::of,
                            ProcessHandle::current,
                            pid -> "999999".equals(pid) ? targetVm : null,
                            JvmAttachService.DEFAULT_ATTACH_TIMEOUT);

            AttachResult result = service.attach("999999");

            assertThat(result.isSuccessful()).isTrue();
            assertThat(result.virtualMachine()).contains(targetVm);
        }
    }
}
