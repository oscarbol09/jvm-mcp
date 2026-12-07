package dev.jvmmcp.core.jmx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.jvmmcp.core.model.BlockedThreadDetail;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.stream.LongStream;
import javax.management.MBeanServerConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

class BlockedThreadScanTest {
    private ThreadMXBean bean;
    private ThreadMXBeanClient client;
    private MockedStatic<ManagementFactory> factory;

    @BeforeEach
    void setUp() throws Exception {
        bean = mock(ThreadMXBean.class);
        when(bean.isThreadContentionMonitoringSupported()).thenReturn(true);
        when(bean.isThreadContentionMonitoringEnabled()).thenReturn(true);
        factory = mockStatic(ManagementFactory.class);
        factory.when(
                        () ->
                                ManagementFactory.newPlatformMXBeanProxy(
                                        any(), anyString(), eq(ThreadMXBean.class)))
                .thenReturn(bean);
        client = new ThreadMXBeanClient(mock(MBeanServerConnection.class));
    }

    @AfterEach
    void tearDown() {
        factory.close();
    }

    @Test
    void fetchesFullDetailsOnlyForBlockedCandidates() throws Exception {
        when(bean.getAllThreadIds()).thenReturn(new long[] {1, 2, 3});
        doReturn(
                        new ThreadInfo[] {
                            info(1, Thread.State.RUNNABLE),
                            info(2, Thread.State.BLOCKED),
                            info(3, Thread.State.WAITING)
                        })
                .when(bean)
                .getThreadInfo(new long[] {1, 2, 3}, 0);
        ThreadInfo detail = info(2, Thread.State.BLOCKED);
        when(detail.getBlockedTime()).thenReturn(100L);
        when(detail.getBlockedCount()).thenReturn(3L);
        when(detail.getLockName()).thenReturn("java.lang.Object@1");
        when(detail.getLockOwnerId()).thenReturn(42L);
        when(detail.getLockOwnerName()).thenReturn("lock-holder");
        when(detail.getStackTrace())
                .thenReturn(
                        new StackTraceElement[] {
                            new StackTraceElement("Worker", "run", "Worker.java", 12)
                        });
        when(bean.getThreadInfo(new long[] {2}, true, true)).thenReturn(new ThreadInfo[] {detail});

        var result = client.findBlockedThreads(100);

        assertThat(result).hasSize(1);
        BlockedThreadDetail blocked = result.getFirst();
        assertThat(blocked.threadId()).isEqualTo(2);
        assertThat(blocked.threadName()).isEqualTo("worker-2");
        assertThat(blocked.blockedTimeMs()).isEqualTo(100L);
        assertThat(blocked.blockedCount()).isEqualTo(3);
        assertThat(blocked.lockName()).isEqualTo("java.lang.Object@1");
        assertThat(blocked.lockOwnerId()).isEqualTo(42L);
        assertThat(blocked.lockOwnerName()).isEqualTo("lock-holder");
        assertThat(blocked.stackTrace()).hasSize(1);
        assertThat(blocked.stackTrace().getFirst().toString())
                .isEqualTo("Worker.run(Worker.java:12)");
        verify(bean).getThreadInfo(new long[] {2}, true, true);
        verify(bean, never()).dumpAllThreads(anyBoolean(), anyBoolean());
    }

    @Test
    void avoidsDetailedQueryWhenNoThreadsAreBlocked() throws Exception {
        when(bean.getAllThreadIds()).thenReturn(new long[] {1, 2});
        doReturn(new ThreadInfo[] {null, info(2, Thread.State.TIMED_WAITING)})
                .when(bean)
                .getThreadInfo(new long[] {1, 2}, 0);

        assertThat(client.findBlockedThreads(0)).isEmpty();

        verify(bean).getThreadInfo(new long[] {1, 2}, 0);
        verify(bean, never()).getThreadInfo(any(long[].class), anyBoolean(), anyBoolean());
        verify(bean, never()).dumpAllThreads(anyBoolean(), anyBoolean());
    }

    @Test
    void boundsBothShallowAndDetailedQueriesToFiveHundredIds() throws Exception {
        long[] ids = LongStream.rangeClosed(1, 501).toArray();
        when(bean.getAllThreadIds()).thenReturn(ids);
        ThreadInfo[] infos =
                Arrays.stream(ids)
                        .mapToObj(id -> info(id, Thread.State.BLOCKED))
                        .toArray(ThreadInfo[]::new);
        when(bean.getThreadInfo(any(long[].class), eq(0)))
                .thenAnswer(
                        invocation ->
                                Arrays.stream((long[]) invocation.getArgument(0))
                                        .mapToObj(id -> infos[(int) id - 1])
                                        .toArray(ThreadInfo[]::new));
        when(bean.getThreadInfo(any(long[].class), eq(true), eq(true)))
                .thenAnswer(
                        invocation ->
                                Arrays.stream((long[]) invocation.getArgument(0))
                                        .mapToObj(id -> infos[(int) id - 1])
                                        .toArray(ThreadInfo[]::new));

        assertThat(client.findBlockedThreads(0))
                .extracting(BlockedThreadDetail::threadId)
                .containsExactlyElementsOf(Arrays.stream(ids).boxed().toList());

        ArgumentCaptor<long[]> shallow = ArgumentCaptor.forClass(long[].class);
        ArgumentCaptor<long[]> detailed = ArgumentCaptor.forClass(long[].class);
        verify(bean, times(2)).getThreadInfo(shallow.capture(), eq(0));
        verify(bean, times(2)).getThreadInfo(detailed.capture(), eq(true), eq(true));
        assertThat(shallow.getAllValues()).extracting(a -> a.length).containsExactly(500, 1);
        assertThat(detailed.getAllValues()).extracting(a -> a.length).containsExactly(500, 1);
        verify(bean, never()).dumpAllThreads(anyBoolean(), anyBoolean());
    }

    @Test
    void skipsThreadsThatExitOrUnblockBetweenSnapshots() throws Exception {
        when(bean.getAllThreadIds()).thenReturn(new long[] {1, 2, 3});
        doReturn(
                        new ThreadInfo[] {
                            info(1, Thread.State.BLOCKED),
                            info(2, Thread.State.BLOCKED),
                            info(3, Thread.State.BLOCKED)
                        })
                .when(bean)
                .getThreadInfo(new long[] {1, 2, 3}, 0);
        doReturn(
                        new ThreadInfo[] {
                            null, info(2, Thread.State.RUNNABLE), info(3, Thread.State.BLOCKED)
                        })
                .when(bean)
                .getThreadInfo(new long[] {1, 2, 3}, true, true);

        assertThat(client.findBlockedThreads(0))
                .extracting(BlockedThreadDetail::threadId)
                .containsExactly(3L);
    }

    @Test
    void toleratesUnavailableShallowOrDetailedSnapshots() throws Exception {
        when(bean.getAllThreadIds()).thenReturn(new long[] {1});
        when(bean.getThreadInfo(new long[] {1}, 0)).thenReturn(null);
        assertThat(client.findBlockedThreads(0)).isEmpty();
        verify(bean, never()).getThreadInfo(any(long[].class), anyBoolean(), anyBoolean());

        doReturn(new ThreadInfo[] {info(1, Thread.State.BLOCKED)})
                .when(bean)
                .getThreadInfo(new long[] {1}, 0);
        when(bean.getThreadInfo(new long[] {1}, true, true)).thenReturn(null);
        assertThat(client.findBlockedThreads(0)).isEmpty();
        verify(bean).getThreadInfo(new long[] {1}, true, true);
    }

    @Test
    void appliesPositiveThresholdToDetailedSnapshot() throws Exception {
        when(bean.getAllThreadIds()).thenReturn(new long[] {1});
        doReturn(new ThreadInfo[] {info(1, Thread.State.BLOCKED)})
                .when(bean)
                .getThreadInfo(new long[] {1}, 0);
        ThreadInfo detail = info(1, Thread.State.BLOCKED);
        when(bean.getThreadInfo(new long[] {1}, true, true)).thenReturn(new ThreadInfo[] {detail});
        when(detail.getBlockedTime()).thenReturn(99L, -1L, 100L);

        assertThat(client.findBlockedThreads(100)).isEmpty();
        assertThat(client.findBlockedThreads(100)).isEmpty();
        assertThat(client.findBlockedThreads(100)).hasSize(1);
    }

    @Test
    void listsBlockedThreadsWithoutBlockedTimeWhenMonitoringCannotBeEnabled() throws Exception {
        when(bean.isThreadContentionMonitoringEnabled()).thenReturn(false);
        doThrow(new SecurityException("read-only"))
                .when(bean)
                .setThreadContentionMonitoringEnabled(true);
        when(bean.getAllThreadIds()).thenReturn(new long[] {7});
        doReturn(new ThreadInfo[] {info(7, Thread.State.BLOCKED)})
                .when(bean)
                .getThreadInfo(new long[] {7}, 0);
        ThreadInfo detail = info(7, Thread.State.BLOCKED);
        when(detail.getBlockedTime()).thenReturn(-1L);
        when(bean.getThreadInfo(new long[] {7}, true, true)).thenReturn(new ThreadInfo[] {detail});

        var result = client.findBlockedThreads(0);

        assertThat(result).hasSize(1);
        assertThat(result.getFirst().threadId()).isEqualTo(7);
        assertThat(result.getFirst().blockedTimeMs()).isNull();
    }

    @Test
    void ignoresUnsupportedContentionMonitoringOnTheTarget() throws Exception {
        when(bean.isThreadContentionMonitoringSupported()).thenReturn(true);
        when(bean.isThreadContentionMonitoringEnabled()).thenReturn(false);
        doThrow(new UnsupportedOperationException("no"))
                .when(bean)
                .setThreadContentionMonitoringEnabled(true);
        when(bean.getAllThreadIds()).thenReturn(new long[0]);

        assertThat(client.findBlockedThreads(0)).isEmpty();
    }

    private static ThreadInfo info(long id, Thread.State state) {
        ThreadInfo info = mock(ThreadInfo.class);
        when(info.getThreadId()).thenReturn(id);
        when(info.getThreadName()).thenReturn("worker-" + id);
        when(info.getThreadState()).thenReturn(state);
        when(info.getStackTrace()).thenReturn(new StackTraceElement[0]);
        return info;
    }
}
