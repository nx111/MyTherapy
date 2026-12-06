package medichine.mediacationalert.mytherapy.companion;

import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31)
public class LinkRuntimeReadTest {
    @Test public void readersSeeCommittedPairingWhileTheNextTransactionIsBlocked() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        LinkRuntime runtime = LinkRuntime.get(app);
        CompanionLink.requestPair(app, "watch", "手表", 1, "测试");
        String pendingId = CompanionLink.pendingId(app);
        assertFalse(pendingId.isEmpty());

        ExecutorService threads = Executors.newFixedThreadPool(2);
        CountDownLatch changed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> writer = threads.submit(() -> runtime.edit(protocol -> {
            protocol.retire("pending", false, System.currentTimeMillis());
            changed.countDown();
            try {
                if (!release.await(20, TimeUnit.SECONDS)) throw new AssertionError("Writer not released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }));
        try {
            assertTrue(changed.await(10, TimeUnit.SECONDS));
            threads.submit(() -> {
                assertEquals(pendingId, CompanionLink.pendingId(app));
                assertEquals("测试", CompanionLink.pendingAccountName(app));
                assertEquals("", CompanionLink.pairId(app));
                assertFalse(CompanionLink.isDraining(app));
                assertEquals(0, CompanionLink.queued(app));
            }).get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            threads.shutdown();
            writer.get(10, TimeUnit.SECONDS);
        }
        assertEquals("", CompanionLink.pendingId(app));
    }
}
