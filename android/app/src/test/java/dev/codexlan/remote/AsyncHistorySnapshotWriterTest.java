package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class AsyncHistorySnapshotWriterTest {
    @Test public void capturesSnapshotsOffCallerThread() throws Exception {
        ExecutorService worker=Executors.newSingleThreadExecutor();
        CountDownLatch saved=new CountDownLatch(1);
        AtomicReference<Thread> captureThread=new AtomicReference<>();
        AtomicReference<Exception> failure=new AtomicReference<>();
        Thread caller=Thread.currentThread();
        try{
            AsyncHistorySnapshotWriter writer=new AsyncHistorySnapshotWriter(
                worker,
                ()->{captureThread.set(Thread.currentThread());return "{}";},
                snapshot->{assertEquals("{}",snapshot);},
                error->{failure.set(error);saved.countDown();}
            );
            writer.request();
            assertTrue(saved.await(3,TimeUnit.SECONDS));
            assertNull(failure.get());
            assertNotSame(caller,captureThread.get());
        }finally{worker.shutdownNow();}
    }

    @Test public void coalescesRequestsWhileSnapshotIsBeingWritten() throws Exception {
        ExecutorService worker=Executors.newSingleThreadExecutor();
        CountDownLatch firstCapture=new CountDownLatch(1);
        CountDownLatch releaseFirstCapture=new CountDownLatch(1);
        CountDownLatch completed=new CountDownLatch(2);
        AtomicInteger captures=new AtomicInteger();
        List<String> saved=Collections.synchronizedList(new ArrayList<>());
        AtomicReference<Exception> failure=new AtomicReference<>();
        try{
            AsyncHistorySnapshotWriter writer=new AsyncHistorySnapshotWriter(
                worker,
                ()->{
                    int value=captures.incrementAndGet();
                    if(value==1){firstCapture.countDown();releaseFirstCapture.await();}
                    return Integer.toString(value);
                },
                saved::add,
                error->{failure.set(error);completed.countDown();}
            );
            writer.request();
            assertTrue(firstCapture.await(3,TimeUnit.SECONDS));
            writer.request();
            writer.request();
            writer.request();
            releaseFirstCapture.countDown();
            assertTrue(completed.await(3,TimeUnit.SECONDS));
            assertNull(failure.get());
            assertEquals(2,captures.get());
            assertEquals(java.util.Arrays.asList("1","2"),saved);
        }finally{releaseFirstCapture.countDown();worker.shutdownNow();}
    }
}
