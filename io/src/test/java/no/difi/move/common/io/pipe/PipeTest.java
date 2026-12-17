package no.difi.move.common.io.pipe;

import lombok.Lombok;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PipeTest {

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final List<Throwable> rejected = new CopyOnWriteArrayList<>();
    private final Reject reject = rejected::add;

    @AfterEach
    void shutdown() {
        executor.shutdownNow();
    }

    @Test
    void returnsWhatTheWriterWrote() throws IOException {
        Pipe pipe = Pipe.of(executor, "test", inlet -> write(inlet, "the whole file"), reject);

        try (InputStream outlet = pipe.outlet()) {
            assertThat(read(outlet)).isEqualTo("the whole file");
        }
        assertThat(rejected).isEmpty();
    }

    @Test
    void readingFailsWhereTheWriterFailed() throws IOException {
        IllegalStateException failure = new IllegalStateException("broken off");
        Pipe pipe = Pipe.of(executor, "test", inlet -> {
            write(inlet, "half the ");
            throw failure;
        }, reject);

        try (InputStream outlet = pipe.outlet()) {
            assertThat(new String(outlet.readNBytes(9), UTF_8)).isEqualTo("half the ");
            assertThatThrownBy(outlet::read).isInstanceOf(IOException.class).hasCause(failure);
            // Rejected before the reader could see where the writer failed
            assertThat(rejected).containsExactly(failure);
            // Also when reading again, and when reading into an array
            assertThatThrownBy(() -> outlet.read(new byte[10])).isInstanceOf(IOException.class).hasCause(failure);
        }
        assertThat(rejected).containsExactly(failure);
    }

    @Test
    void readingFailsWithoutAnEndOfFileException() throws IOException {
        // Readers like ZipInputStream.getNextEntry take an EOFException for the end
        EOFException failure = new EOFException("unexpected end of the response");
        Pipe pipe = Pipe.of(executor, "test", inlet -> {
            throw Lombok.sneakyThrow(failure);
        }, reject);

        try (InputStream outlet = pipe.outlet()) {
            assertThatThrownBy(outlet::readAllBytes)
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(EOFException.class)
                .hasCause(failure);
        }
        assertThat(rejected).containsExactly(failure);
    }

    @Test
    void readingAZipCutOffBetweenEntriesFails() throws IOException {
        // As when a download breaks off: ZipInputStream would else take the end for the end of the last entry
        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        int endOfFirstEntry;
        try (ZipOutputStream zipOutputStream = new ZipOutputStream(zip)) {
            zipOutputStream.putNextEntry(new ZipEntry("manifest.xml"));
            zipOutputStream.write("<manifest/>".getBytes(UTF_8));
            zipOutputStream.closeEntry();
            endOfFirstEntry = zip.size();
            zipOutputStream.putNextEntry(new ZipEntry("attachment.pdf"));
            zipOutputStream.write("the attachment".getBytes(UTF_8));
            zipOutputStream.closeEntry();
        }
        IllegalStateException failure = new IllegalStateException("download broken off");
        Pipe pipe = Pipe.of(executor, "download", inlet -> {
            try {
                inlet.write(zip.toByteArray(), 0, endOfFirstEntry);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            throw failure;
        }, reject);

        try (ZipInputStream zipInputStream = new ZipInputStream(pipe.outlet())) {
            assertThat(zipInputStream.getNextEntry()).extracting(ZipEntry::getName).isEqualTo("manifest.xml");
            assertThat(read(zipInputStream)).isEqualTo("<manifest/>");
            assertThatThrownBy(zipInputStream::getNextEntry).isInstanceOf(IOException.class).hasRootCause(failure);
        }
        assertThat(rejected).containsExactly(failure);
    }

    @Test
    void readingFailsWhenTheWriterThrowsAnError() throws IOException {
        AssertionError failure = new AssertionError("error");
        Pipe pipe = Pipe.of(executor, "test", inlet -> {
            write(inlet, "half the ");
            throw failure;
        }, reject);

        try (InputStream outlet = pipe.outlet()) {
            assertThatThrownBy(outlet::readAllBytes).isInstanceOf(IOException.class).hasCause(failure);
        }
        assertThat(rejected).containsExactly(failure);
    }

    @Test
    void readingFailsAlsoWhenRejectThrows() throws IOException {
        IllegalStateException failure = new IllegalStateException("broken off");
        Pipe pipe = Pipe.of(executor, "test", inlet -> {
            throw failure;
        }, t -> {
            throw new IllegalStateException("reject failed");
        });

        try (InputStream outlet = pipe.outlet()) {
            assertThatThrownBy(outlet::readAllBytes).isInstanceOf(IOException.class).hasCause(failure);
        }
    }

    @Test
    void ofThrowsWhenTheWriterCannotBeStarted() {
        RejectedExecutionException full = new RejectedExecutionException("No thread available");

        assertThatThrownBy(() -> Pipe.of(task -> {
            throw full;
        }, "test", inlet -> write(inlet, "never"), reject)).isSameAs(full);
        assertThat(rejected).isEmpty();
    }

    @Test
    void readingFailsAlsoWhenTheWriterClosedTheInletBeforeItFailed() throws IOException {
        IllegalStateException failure = new IllegalStateException("broken off");
        Pipe pipe = Pipe.of(executor, "test", inlet -> {
            write(inlet, "half the ");
            close(inlet);
            throw failure;
        }, reject);

        try (InputStream outlet = pipe.outlet()) {
            assertThatThrownBy(outlet::readAllBytes).isInstanceOf(IOException.class).hasCause(failure);
        }
        assertThat(rejected).containsExactly(failure);
    }

    @Test
    void writerFailsWhenTheReaderClosesBeforeTheEnd() throws Exception {
        CountDownLatch failed = new CountDownLatch(1);
        Pipe pipe = Pipe.of(executor, "test", inlet -> {
            while (true) {
                write(inlet, "more than the reader wants ");
            }
        }, t -> {
            rejected.add(t);
            failed.countDown();
        });

        InputStream outlet = pipe.outlet();
        assertThat(outlet.read()).isNotNegative();
        outlet.close();

        assertThat(failed.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected).singleElement().isInstanceOf(UncheckedIOException.class);
    }

    @Test
    void writerThatFailsAfterTheReaderClosedIsRejected() throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch readerClosed = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        IllegalStateException failure = new IllegalStateException("broken off");
        Pipe pipe = Pipe.of(executor, "test", inlet -> {
            write(inlet, "a little");
            written.countDown();
            await(readerClosed);
            throw failure;
        }, t -> {
            rejected.add(t);
            done.countDown();
        });

        await(written);
        pipe.outlet().close();
        readerClosed.countDown();

        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected).containsExactly(failure);
    }

    @Test
    void readingTheEndOfAChainFailsWhenTheFirstWriterFails() throws IOException {
        IllegalStateException failure = new IllegalStateException("broken off");
        Pipe pipe = Pipe.of(executor, "first", inlet -> {
            write(inlet, "half the ");
            throw failure;
        }, reject).andThen("second", PipeTest::copy).andThen("third", PipeTest::copy);

        try (InputStream outlet = pipe.outlet()) {
            assertThatThrownBy(outlet::readAllBytes).isInstanceOf(IOException.class).hasRootCause(failure);
        }
        // The failure that caused the others went to reject first
        assertThat(rejected.getFirst()).isSameAs(failure);
    }

    @Test
    void readingTheEndOfAChainFailsWhenALaterWriterFails() throws Exception {
        IllegalStateException failure = new IllegalStateException("broken off");
        CountDownLatch firstDone = new CountDownLatch(1);
        Pipe pipe = Pipe.of(executor, "first", inlet -> {
            try {
                // Far more than the pipe can hold, so the first writer waits for a reader
                for (int i = 0; i < 100_000; i++) {
                    write(inlet, "more than the second one reads ");
                }
            } finally {
                firstDone.countDown();
            }
        }, reject).andThen("second", (outlet, inlet) -> {
            write(inlet, "half the ");
            throw failure;
        });

        try (InputStream outlet = pipe.outlet()) {
            assertThatThrownBy(outlet::readAllBytes).isInstanceOf(IOException.class).hasCause(failure);
        }
        // The first writer is not left waiting for a reader that is gone
        assertThat(firstDone.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected.getFirst()).isSameAs(failure);
    }

    @Test
    void andThenClosesItsInputWhenTheWriterCannotBeStarted() throws Exception {
        CountDownLatch firstFailed = new CountDownLatch(1);
        AtomicReference<Executor> current = new AtomicReference<>(executor);
        Pipe first = Pipe.of(task -> current.get().execute(task), "first", inlet -> {
            for (int i = 0; i < 100_000; i++) {
                write(inlet, "more than the pipe holds ");
            }
        }, t -> {
            rejected.add(t);
            if (t instanceof UncheckedIOException) {
                firstFailed.countDown();
            }
        });
        RejectedExecutionException full = new RejectedExecutionException("No thread available");
        current.set(task -> {
            throw full;
        });

        assertThatThrownBy(() -> first.andThen("second", PipeTest::copy)).isSameAs(full);
        // The first writer is not left waiting for a reader that is never started
        assertThat(firstFailed.await(10, TimeUnit.SECONDS)).isTrue();
        // The failure to start went to reject before the failure that closing the input caused in the first writer
        assertThat(rejected).hasSize(2);
        assertThat(rejected.getFirst()).isSameAs(full);
        assertThat(rejected.get(1)).isInstanceOf(UncheckedIOException.class);
    }

    @Test
    void andThenClosesItsInputAlsoWhenRejectThrowsAnError() throws Exception {
        CountDownLatch firstFailed = new CountDownLatch(1);
        AssertionError rejectFailed = new AssertionError("reject failed");
        AtomicReference<Executor> current = new AtomicReference<>(executor);
        Pipe first = Pipe.of(task -> current.get().execute(task), "first", inlet -> {
            for (int i = 0; i < 100_000; i++) {
                write(inlet, "more than the pipe holds ");
            }
        }, t -> {
            if (t instanceof RejectedExecutionException) {
                throw rejectFailed;
            }
            rejected.add(t);
            firstFailed.countDown();
        });
        RejectedExecutionException full = new RejectedExecutionException("No thread available");
        current.set(task -> {
            throw full;
        });

        // The failure to start is kept with the error from reject
        assertThatThrownBy(() -> first.andThen("second", PipeTest::copy))
            .isSameAs(rejectFailed)
            .hasSuppressedException(full);
        // The first writer is not left waiting for a reader that is never started
        assertThat(firstFailed.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected).singleElement().isInstanceOf(UncheckedIOException.class);
    }

    @Test
    void andFinallyFailsWhenTheWriterFails() {
        IllegalStateException failure = new IllegalStateException("broken off");
        Pipe pipe = Pipe.of(executor, "test", inlet -> {
            write(inlet, "half the ");
            throw failure;
        }, reject);

        assertThatThrownBy(() -> pipe.andFinally(PipeOperations.copyTo(OutputStream.nullOutputStream())))
            .isInstanceOf(PipeRuntimeException.class)
            .hasRootCause(failure);
        assertThat(rejected.getFirst()).isSameAs(failure);
    }

    @Test
    void andFinallyClosesTheOutletWhenTheReaderFails() throws Exception {
        CountDownLatch writerFailed = new CountDownLatch(1);
        IllegalStateException failure = new IllegalStateException("reader failed");
        Pipe pipe = Pipe.of(executor, "test", inlet -> {
            for (int i = 0; i < 100_000; i++) {
                write(inlet, "more than the pipe holds ");
            }
        }, t -> {
            rejected.add(t);
            if (t instanceof UncheckedIOException) {
                writerFailed.countDown();
            }
        });

        assertThatThrownBy(() -> pipe.andFinally(outlet -> {
            throw failure;
        })).isSameAs(failure);
        // The writer is not left waiting for a reader that is gone
        assertThat(writerFailed.await(10, TimeUnit.SECONDS)).isTrue();
        // The reader's failure went to reject before the failure that closing the outlet caused in the writer
        assertThat(rejected).hasSize(2);
        assertThat(rejected.getFirst()).isSameAs(failure);
        assertThat(rejected.get(1)).isInstanceOf(UncheckedIOException.class);
    }

    private static void copy(InputStream input, OutputStream output) {
        try {
            input.transferTo(output);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(InputStream input) throws IOException {
        return new String(input.readAllBytes(), UTF_8);
    }

    private static void write(OutputStream output, String text) {
        try {
            output.write(text.getBytes(UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void close(OutputStream output) {
        try {
            output.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
