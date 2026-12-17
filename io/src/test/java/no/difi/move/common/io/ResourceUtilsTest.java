package no.difi.move.common.io;

import no.difi.move.common.io.pipe.Pipe;
import no.difi.move.common.io.pipe.Plumber;
import no.difi.move.common.io.pipe.Reject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.core.io.WritableResource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.core.io.buffer.PooledDataBuffer;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Reading a pipe can wait forever when something is wrong
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ResourceUtilsTest {

    @Test
    void toByteArray_shouldReturnByteArray() throws IOException {
        Resource resource = mock(Resource.class);
        byte[] content = "test data".getBytes();
        when(resource.getInputStream()).thenReturn(new ByteArrayInputStream(content));

        byte[] result = ResourceUtils.toByteArray(resource);

        assertThat(result).isEqualTo(content);
    }

    @Test
    void toByteArray_shouldThrowIllegalStateExceptionOnIOException() throws IOException {
        Resource resource = mock(Resource.class);
        when(resource.getInputStream()).thenThrow(new IOException("test error"));

        assertThatThrownBy(() -> ResourceUtils.toByteArray(resource))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Couldn't create byte[] out of resource");
    }

    @Test
    void toString_shouldReturnString() throws IOException {
        Resource resource = mock(Resource.class);
        String content = "test string";
        when(resource.getInputStream()).thenReturn(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));

        String result = ResourceUtils.toString(resource, StandardCharsets.UTF_8);

        assertThat(result).isEqualTo(content);
    }

    @Test
    void toString_shouldThrowIllegalStateExceptionOnIOException() throws IOException {
        Resource resource = mock(Resource.class);
        when(resource.getInputStream()).thenThrow(new IOException("test error"));

        assertThatThrownBy(() -> ResourceUtils.toString(resource, StandardCharsets.UTF_8))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Couldn't create String out of resource");
    }

    @Test
    void deleteFileIfItExists_shouldDeleteFile(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve("test.txt");
        Files.writeString(file, "content");
        Resource resource = mock(Resource.class);
        when(resource.isFile()).thenReturn(true);
        when(resource.exists()).thenReturn(true);
        when(resource.getFile()).thenReturn(file.toFile());

        ResourceUtils.deleteFileIfItExists(resource);

        assertThat(file).doesNotExist();
    }

    @Test
    void deleteFileIfItExists_shouldDoNothingIfResourceNotFile() throws IOException {
        Resource resource = mock(Resource.class);
        when(resource.isFile()).thenReturn(false);

        ResourceUtils.deleteFileIfItExists(resource);

        verify(resource, never()).getFile();
    }

    @Test
    void copy_ResourceToOutputStream_shouldCopyContent() throws IOException {
        Resource resource = mock(Resource.class);
        byte[] content = "copy this".getBytes();
        when(resource.getInputStream()).thenReturn(new ByteArrayInputStream(content));
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();

        int bytesCopied = ResourceUtils.copy(resource, outputStream);

        assertThat(bytesCopied).isEqualTo(content.length);
        assertThat(outputStream.toByteArray()).isEqualTo(content);
    }

    @Test
    void copy_InputStreamToWritableResource_shouldCopyContent() throws IOException {
        byte[] content = "copy that".getBytes();
        InputStream inputStream = new ByteArrayInputStream(content);
        WritableResource writableResource = mock(WritableResource.class);
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        when(writableResource.getOutputStream()).thenReturn(outputStream);

        int bytesCopied = ResourceUtils.copy(inputStream, writableResource);

        assertThat(bytesCopied).isEqualTo(content.length);
        assertThat(outputStream.toByteArray()).isEqualTo(content);
    }

    @Test
    void copy_ResourceToWritableResource_shouldCopyContent() throws IOException {
        Resource resource = mock(Resource.class);
        byte[] content = "copy everything".getBytes();
        when(resource.getInputStream()).thenReturn(new ByteArrayInputStream(content));
        WritableResource writableResource = mock(WritableResource.class);
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        when(writableResource.getOutputStream()).thenReturn(outputStream);

        int bytesCopied = ResourceUtils.copy(resource, writableResource);

        assertThat(bytesCopied).isEqualTo(content.length);
        assertThat(outputStream.toByteArray()).isEqualTo(content);
    }

    @Test
    void copy_FluxToWritableResource_shouldCopyContent() throws IOException {
        byte[] content = "flux data".getBytes();
        DataBuffer dataBuffer = new DefaultDataBufferFactory().wrap(content);
        Flux<DataBuffer> flux = Flux.just(dataBuffer);
        WritableResource writableResource = mock(WritableResource.class);
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        when(writableResource.getOutputStream()).thenReturn(outputStream);

        ResourceUtils.copy(flux, writableResource);

        assertThat(outputStream.toByteArray()).isEqualTo(content);
    }

    @Test
    void copy_FluxToWritableResource_withLargePayload_shouldCopyContent() throws IOException {
        int size = 1024 * 1024; // 1 MB
        byte[] content = new byte[size];
        for (int i = 0; i < size; i++) {
            content[i] = (byte) (i % 256);
        }

        DefaultDataBufferFactory factory = new DefaultDataBufferFactory();
        int bufferSize = 8192;
        Flux<DataBuffer> flux = Flux.range(0, (size + bufferSize - 1) / bufferSize)
            .map(i -> {
                int start = i * bufferSize;
                int length = Math.min(bufferSize, size - start);
                byte[] chunk = new byte[length];
                System.arraycopy(content, start, chunk, 0, length);
                return factory.wrap(chunk);
            });

        WritableResource writableResource = mock(WritableResource.class);
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        when(writableResource.getOutputStream()).thenReturn(outputStream);

        ResourceUtils.copy(flux, writableResource);

        assertThat(outputStream.toByteArray()).isEqualTo(content);
    }

    @Test
    void createPipedResource_shouldReturnPipeResource() {
        Flux<DataBuffer> flux = Flux.empty();
        Plumber plumber = mock(Plumber.class);
        Reject reject = mock(Reject.class);
        Pipe pipe = mock(Pipe.class);
        when(plumber.pipe(anyString(), any(), any())).thenReturn(pipe);

        Resource result = ResourceUtils.createPipedResource(flux, plumber, reject);

        assertThat(result).isNotNull();
        verify(plumber).pipe(eq("Converting Flux<DataBuffer> to InputStream"), any(), eq(reject));
    }

    @Test
    void createPipedResource_returnsWhatTheFluxEmits() throws IOException {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        Flux<DataBuffer> flux = Flux.just("the ", "whole ", "file").map(ResourceUtilsTest::buffer);

        Resource resource = ResourceUtils.createPipedResource(flux, new Plumber(new SimpleAsyncTaskExecutor()), rejected::add);

        try (InputStream inputStream = resource.getInputStream()) {
            assertThat(new String(inputStream.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("the whole file");
        }
        assertThat(rejected).isEmpty();
    }

    @Test
    void createPipedResource_returnsWhatTheFluxEmitsInOtherThreads() throws IOException {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        Flux<DataBuffer> flux = Flux.interval(Duration.ofMillis(50)).take(3).map(i -> buffer("part" + i + " "));

        Resource resource = ResourceUtils.createPipedResource(flux, new Plumber(new SimpleAsyncTaskExecutor()), rejected::add);

        try (InputStream inputStream = resource.getInputStream()) {
            assertThat(new String(inputStream.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("part0 part1 part2 ");
        }
        assertThat(rejected).isEmpty();
    }

    @Test
    void createPipedResource_readingFailsWhenTheFluxFails() throws IOException {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        IllegalStateException failure = new IllegalStateException("connection reset");
        Flux<DataBuffer> flux = Flux.concat(Flux.just(buffer("half")), Flux.error(failure));

        Resource resource = ResourceUtils.createPipedResource(flux, new Plumber(new SimpleAsyncTaskExecutor()), rejected::add);

        try (InputStream inputStream = resource.getInputStream()) {
            assertThat(new String(inputStream.readNBytes(4), StandardCharsets.UTF_8)).isEqualTo("half");
            assertThatThrownBy(inputStream::read).isInstanceOf(IOException.class).hasCause(failure);
        }
        assertThat(rejected).containsExactly(failure);
    }

    @Test
    void createPipedResource_closingTheStreamCancelsAFluxThatEmitsNothingMore() throws Exception {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch writerDone = new CountDownLatch(1);
        Flux<DataBuffer> flux = Flux.concat(Flux.just(buffer("first")), Flux.<DataBuffer>never())
            .doOnCancel(cancelled::countDown);
        Plumber plumber = new Plumber(task -> new Thread(() -> {
            try {
                task.run();
            } finally {
                writerDone.countDown();
            }
        }).start());

        Resource resource = ResourceUtils.createPipedResource(flux, plumber, rejected::add);

        try (InputStream inputStream = resource.getInputStream()) {
            assertThat(new String(inputStream.readNBytes(5), StandardCharsets.UTF_8)).isEqualTo("first");
        }
        // The writer is not left waiting for the flux forever
        assertThat(cancelled.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(writerDone.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected).isEmpty();
    }

    @Test
    void createPipedResource_closingTheStreamWhileAFluxInAnotherThreadWritesIsNotRejected() throws Exception {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        CountDownLatch writerDone = new CountDownLatch(1);
        // Far more than the pipe holds, emitted in a scheduler's thread
        Flux<DataBuffer> flux = Flux.range(0, 1000)
            .<DataBuffer>map(i -> DefaultDataBufferFactory.sharedInstance.wrap(new byte[8192]))
            .publishOn(Schedulers.parallel());
        Plumber plumber = new Plumber(task -> new Thread(() -> {
            try {
                task.run();
            } finally {
                writerDone.countDown();
            }
        }).start());

        Resource resource = ResourceUtils.createPipedResource(flux, plumber, rejected::add);

        try (InputStream inputStream = resource.getInputStream()) {
            assertThat(inputStream.read()).isNotNegative();
        }
        assertThat(writerDone.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected).isEmpty();
    }

    @Test
    void createPipedResource_aSynchronousFluxCanWaitForTheReaderBetweenBuffers() throws Exception {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        Semaphore read = new Semaphore(0);
        // Emits in the writer's thread, and only after the reader got the buffer before
        Flux<DataBuffer> flux = Flux.<DataBuffer, Integer>generate(() -> 0, (i, sink) -> {
            if (i == 3) {
                sink.complete();
            } else if (i > 0 && !tryAcquire(read)) {
                sink.error(new IllegalStateException("The reader did not get the buffer before"));
            } else {
                sink.next(buffer("part" + i + " "));
            }
            return i + 1;
        });

        Resource resource = ResourceUtils.createPipedResource(flux, new Plumber(new SimpleAsyncTaskExecutor()), rejected::add);

        try (InputStream inputStream = resource.getInputStream()) {
            for (int i = 0; i < 3; i++) {
                assertThat(new String(inputStream.readNBytes(6), StandardCharsets.UTF_8)).isEqualTo("part" + i + " ");
                read.release();
            }
            assertThat(inputStream.read()).isNegative();
        }
        assertThat(rejected).isEmpty();
    }

    @Test
    void createPipedResource_closingTheStreamCancelsASynchronousFluxThatWaitsInTheWriter() throws Exception {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch writerDone = new CountDownLatch(1);
        // Waits in the writer's thread, while it subscribes, until it is cancelled
        Flux<DataBuffer> flux = Flux.create(sink -> {
            sink.onCancel(cancelled::countDown);
            sink.next(buffer("first"));
            try {
                cancelled.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Plumber plumber = new Plumber(task -> new Thread(() -> {
            try {
                task.run();
            } finally {
                writerDone.countDown();
            }
        }).start());

        Resource resource = ResourceUtils.createPipedResource(flux, plumber, rejected::add);

        resource.getInputStream().close();
        assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(writerDone.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected).isEmpty();
    }

    @Test
    void createPipedResource_readsWhatASynchronousFluxThatWaitsInTheWriterEmitted() throws Exception {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch writerDone = new CountDownLatch(1);
        // Emits, and then waits in the writer's thread, while it subscribes, until it is cancelled
        Flux<DataBuffer> flux = Flux.create(sink -> {
            sink.onCancel(cancelled::countDown);
            sink.next(buffer("first"));
            try {
                cancelled.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Plumber plumber = new Plumber(task -> new Thread(() -> {
            try {
                task.run();
            } finally {
                writerDone.countDown();
            }
        }).start());

        Resource resource = ResourceUtils.createPipedResource(flux, plumber, rejected::add);

        long start = System.nanoTime();
        try (InputStream inputStream = resource.getInputStream()) {
            assertThat(new String(inputStream.readNBytes(5), StandardCharsets.UTF_8)).isEqualTo("first");
        }
        // Not only when the flux stopped waiting
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(writerDone.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected).isEmpty();
    }

    @Test
    void createPipedResource_closingTheStreamBeforeTheWriterStartsCancelsTheFlux() throws Exception {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        CountDownLatch cancelled = new CountDownLatch(1);
        Flux<DataBuffer> flux = Flux.<DataBuffer>never().doOnCancel(cancelled::countDown);
        AtomicReference<Runnable> writer = new AtomicReference<>();

        Resource resource = ResourceUtils.createPipedResource(flux, new Plumber(writer::set), rejected::add);

        resource.getInputStream().close();
        Thread thread = Thread.ofPlatform().start(writer.get());
        assertThat(cancelled.await(10, TimeUnit.SECONDS)).isTrue();
        thread.join();
        assertThat(rejected).isEmpty();
    }

    @Test
    void createPipedResource_aFailureOfTheFluxAfterTheReaderClosedIsNotRejected() throws Exception {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        CountDownLatch failureDelivered = new CountDownLatch(1);
        // More than the pipe holds, so the writer is still writing it when the flux has failed and the reader closes
        PooledDataBuffer buffer = pooledBuffer(40_000);
        Flux<DataBuffer> flux = Flux.concat(Flux.<DataBuffer>just(buffer), Flux.error(new IllegalStateException("connection reset")))
            // In another thread, so the failure is delivered while the writer writes
            .subscribeOn(Schedulers.boundedElastic())
            // After the failure has reached the writer
            .doFinally(signal -> {
                if (signal == SignalType.ON_ERROR) {
                    failureDelivered.countDown();
                }
            });
        ExecutorService executor = Executors.newCachedThreadPool();

        Resource resource = ResourceUtils.createPipedResource(flux, new Plumber(executor::execute), rejected::add);

        assertThat(failureDelivered.await(10, TimeUnit.SECONDS)).isTrue();
        try (InputStream inputStream = resource.getInputStream()) {
            assertThat(inputStream.read()).isNotNegative();
        }
        executor.shutdown();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected).isEmpty();
        verify(buffer).release();
    }

    @Test
    void createPipedResource_returnsWhatTheFluxEmitsInThreadsThatDieBetweenBuffers() throws Exception {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        Sinks.Many<DataBuffer> sink = Sinks.many().unicast().onBackpressureBuffer();
        CountDownLatch requested = new CountDownLatch(1);
        Flux<DataBuffer> flux = sink.asFlux().doOnRequest(n -> requested.countDown());

        Resource resource = ResourceUtils.createPipedResource(flux, new Plumber(new SimpleAsyncTaskExecutor()), rejected::add);

        // As some schedulers do: the thread that emits the first buffer is gone before the next is emitted
        assertThat(requested.await(10, TimeUnit.SECONDS)).isTrue();
        Thread first = Thread.ofPlatform().start(() -> sink.emitNext(buffer("first "), Sinks.EmitFailureHandler.FAIL_FAST));
        try (InputStream inputStream = resource.getInputStream()) {
            assertThat(new String(inputStream.readNBytes(6), StandardCharsets.UTF_8)).isEqualTo("first ");
            first.join();
            Thread reader = Thread.currentThread();
            Thread.ofPlatform().start(() -> {
                awaitWaiting(reader);
                sink.emitNext(buffer("second"), Sinks.EmitFailureHandler.FAIL_FAST);
                sink.emitComplete(Sinks.EmitFailureHandler.FAIL_FAST);
            });
            assertThat(new String(inputStream.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("second");
        }
        assertThat(rejected).isEmpty();
    }

    @Test
    void createPipedResource_readingFailsWithTheFailureOfTheFlux() throws IOException {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        // Checked, like the PrematureCloseException of Reactor Netty
        IOException failure = new IOException("Connection prematurely closed DURING response");
        Flux<DataBuffer> flux = Flux.concat(Flux.just(buffer("half")), Flux.error(failure));

        Resource resource = ResourceUtils.createPipedResource(flux, new Plumber(new SimpleAsyncTaskExecutor()), rejected::add);

        try (InputStream inputStream = resource.getInputStream()) {
            assertThatThrownBy(inputStream::readAllBytes).isInstanceOf(IOException.class).hasCause(failure);
        }
        assertThat(rejected).containsExactly(failure);
    }

    @Test
    void createPipedResource_cancelsTheFluxAndReleasesItsBuffersWhenTheReaderClosesBeforeTheEnd() throws Exception {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        CountDownLatch cancelled = new CountDownLatch(1);
        List<PooledDataBuffer> emitted = new CopyOnWriteArrayList<>();
        // Together more than the pipe holds, so the writer is still writing when the reader closes. Then the flux
        // emits nothing more, so only cancelling ends it.
        Flux<DataBuffer> flux = Flux.concat(
                Flux.range(0, 10).map(i -> pooledBuffer(20_000)).doOnNext(emitted::add),
                Flux.<DataBuffer>never())
            .subscribeOn(Schedulers.boundedElastic())
            .doOnCancel(cancelled::countDown);
        ExecutorService executor = Executors.newCachedThreadPool();

        Resource resource = ResourceUtils.createPipedResource(flux, new Plumber(executor::execute), rejected::add);

        try (InputStream inputStream = resource.getInputStream()) {
            assertThat(inputStream.read()).isNotNegative();
        }
        assertThat(cancelled.await(10, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        // The reader closing is not a failure
        assertThat(rejected).isEmpty();
        // Once each, written or not
        assertThat(emitted).isNotEmpty();
        // A buffer emitted while the writer stopped is released by the thread that emitted it, maybe a little later
        emitted.forEach(buffer -> verify(buffer, timeout(5000)).release());
        emitted.forEach(buffer -> verify(buffer).release());
    }

    @Test
    void createPipedResource_releasesTheBuffersWhenTheFluxFails() throws Exception {
        List<Throwable> rejected = new CopyOnWriteArrayList<>();
        IllegalStateException failure = new IllegalStateException("connection reset");
        List<PooledDataBuffer> emitted = List.of(pooledBuffer(100), pooledBuffer(100), pooledBuffer(100));
        Flux<DataBuffer> flux = Flux.concat(Flux.fromIterable(emitted), Flux.error(failure));
        ExecutorService executor = Executors.newCachedThreadPool();

        Resource resource = ResourceUtils.createPipedResource(flux, new Plumber(executor::execute), rejected::add);

        try (InputStream inputStream = resource.getInputStream()) {
            assertThatThrownBy(inputStream::readAllBytes).isInstanceOf(IOException.class).hasCause(failure);
        }
        executor.shutdown();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected).containsExactly(failure);
        emitted.forEach(buffer -> verify(buffer).release());
    }

    /**
     * A buffer that must be released, as from Netty.
     */
    private static PooledDataBuffer pooledBuffer(int size) {
        PooledDataBuffer buffer = mock(PooledDataBuffer.class);
        when(buffer.readableByteCount()).thenReturn(size);
        when(buffer.read(any(byte[].class))).thenReturn(buffer);
        when(buffer.isAllocated()).thenReturn(true);
        return buffer;
    }

    private static boolean tryAcquire(Semaphore semaphore) {
        try {
            return semaphore.tryAcquire(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void awaitWaiting(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.TIMED_WAITING && thread.getState() != Thread.State.WAITING
            && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    private static DataBuffer buffer(String text) {
        return DefaultDataBufferFactory.sharedInstance.wrap(text.getBytes(StandardCharsets.UTF_8));
    }
}
