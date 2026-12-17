package no.difi.move.common.io.pipe;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Runs a writer in another thread, and lets the caller read what it writes from {@link #outlet()}.
 * <p>
 * If the writer fails, the failure is given to reject, and reading the outlet fails with an {@link IOException} where
 * the end would have been, with the failure as the cause. The reader reads what was written before the failure, but
 * never sees a normal end of a stream that was cut off. The failure is given to reject before the reader can see it, so
 * the first failure in a chain of pipes is the first one rejected. The IOException is never an
 * {@link java.io.EOFException}, since readers like {@link java.util.zip.ZipInputStream} take that for the end.
 * <p>
 * The inlet is closed when the writer returns or fails. If the writer closes it, that only flushes it, so the reader
 * cannot see the end before the pipe knows whether the writer failed.
 */
@Slf4j
@SuppressWarnings("unused")
public class Pipe {

    private static final int BUFFER_SIZE = 32768;

    private final Executor executor;
    private final String description;
    private final Reject reject;
    private final Inlet inlet;
    private final Outlet outlet;

    private Pipe(Executor executor, String description, Reject reject) {
        this.executor = executor;
        this.description = description;
        this.reject = reject;
        this.inlet = new Inlet();
        this.outlet = new Outlet(description);
        connectInletAndOutlet();
    }

    private void connectInletAndOutlet() {
        try {
            inlet.connect(outlet);
        } catch (IOException e) {
            reject.reject(e);
        }
    }

    public PipedInputStream outlet() {
        return outlet;
    }

    public static Pipe of(Executor executor, String description, Consumer<PipedOutputStream> consumer, Reject reject) {
        Pipe pipe = new Pipe(executor, description, reject);
        pipe.start(() -> consumer.accept(pipe.inlet), null);
        return pipe;
    }

    /**
     * Runs the consumer in another thread, reading this pipe's outlet and writing to the returned pipe. If the consumer
     * fails, this pipe's outlet is closed, so this pipe's writer is not left waiting for a reader. That is also done if
     * the consumer cannot be started: then the failure to start it is given to reject before the outlet is closed, and
     * then thrown.
     */
    public Pipe andThen(String description, BiConsumer<PipedInputStream, PipedOutputStream> consumer) {
        Pipe newPipe = new Pipe(executor, description, reject);
        newPipe.start(() -> consumer.accept(outlet, newPipe.inlet), outlet);
        return newPipe;
    }

    /**
     * Runs the consumer in this thread, reading the outlet, and closes the outlet when it returns or fails. If it fails,
     * the failure is given to reject before the outlet is closed, and then thrown.
     */
    public void andFinally(Consumer<PipedInputStream> consumer) {
        try {
            consumer.accept(outlet);
        } catch (RuntimeException | Error e) {
            // Before the outlet is closed, so the failure that closing causes in the writer is not the one reported first
            rejectQuietly(e);
            throw e;
        } finally {
            try {
                outlet.close();
            } catch (IOException e) {
                reject.reject(e);
            }
        }
    }

    private void start(Runnable writer, @Nullable InputStream input) {
        logBeforeThread(description);
        try {
            executor.execute(() -> run(writer, input));
        } catch (RuntimeException | Error e) {
            if (input != null) {
                // Rejected before the input is closed, so the failure that closing causes in the thread writing the
                // input is not the one reported first. Closed also if reject throws: that thread could else wait for a
                // reader forever.
                try {
                    rejectQuietly(e);
                } finally {
                    closeQuietly(input);
                }
            }
            throw e;
        }
    }

    private void run(Runnable writer, @Nullable InputStream input) {
        try {
            logStart(description);
            writer.run();
            logFinish(description);
        } catch (Throwable t) {
            // Before the inlet is closed: then the reader cannot reach the end without seeing the failure, and it is
            // rejected before any failure it causes further down a chain. Also an Error, as before, since the thread
            // has no one else to tell.
            try {
                outlet.fail(t);
                rejectQuietly(t);
            } finally {
                // After the failure is rejected, so the failure that closing causes in the thread writing the input is
                // not the one reported first
                closeQuietly(input);
            }
        } finally {
            close();
        }
    }

    private void close() {
        try {
            inlet.flush();
            inlet.closeAndSignalEnd();
        } catch (IOException e) {
            rejectQuietly(e);
        }
    }

    private void rejectQuietly(Throwable t) {
        try {
            reject.reject(t);
        } catch (RuntimeException e) {
            // The reader still gets the failure. Nothing would else see this, since the thread is the executor's.
            log.warn("Could not reject the failure of: {}", description, e);
        } catch (Error e) {
            // Not swallowed, but the failure that was to be rejected is kept with it
            if (e != t) {
                e.addSuppressed(t);
            }
            throw e;
        }
    }

    private void closeQuietly(@Nullable InputStream input) {
        if (input == null) {
            return;
        }
        try {
            input.close();
        } catch (IOException e) {
            log.debug("Could not close the input of: {}", description, e);
        }
    }

    private static void logBeforeThread(String description) {
        log.trace("Before thread: {}", description);
    }

    private static void logStart(String description) {
        log.trace("Starting thread: {}", description);
    }

    private static void logFinish(String description) {
        log.trace("Finished thread: {}", description);
    }

    /**
     * Closing it only flushes it. It is closed when the writer returns or fails.
     */
    private static final class Inlet extends PipedOutputStream {

        @Override
        public void close() throws IOException {
            flush();
        }

        private void closeAndSignalEnd() throws IOException {
            super.close();
        }
    }

    /**
     * Fails with an IOException where the end would have been, if the writer failed.
     */
    private static final class Outlet extends PipedInputStream {

        private final String description;
        private volatile @Nullable Throwable failure;

        private Outlet(String description) {
            super(BUFFER_SIZE);
            this.description = description;
        }

        private void fail(Throwable t) {
            failure = t;
        }

        @Override
        public int read() throws IOException {
            return failIfEnd(super.read());
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return failIfEnd(super.read(b, off, len));
        }

        private int failIfEnd(int result) throws IOException {
            Throwable t = failure;
            if (result < 0 && t != null) {
                // Never an EOFException: readers like ZipInputStream.getNextEntry take that for the end
                throw new IOException(description + " failed", t);
            }
            return result;
        }
    }
}
