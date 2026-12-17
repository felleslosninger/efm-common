package no.difi.move.common.io.pipe;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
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
 * <p>
 * A step, the consumer given to {@link #andThen} or {@link #andFinally}, may stop reading before the end: its input is
 * closed when it returns or fails, and the writer before it then fails when it writes more than the pipe holds,
 * instead of waiting for a reader that is gone. That failure is not rejected, since the step chose to stop, or failed
 * itself. It is known by the failure to write being in its chain of causes, so a writer that throws something else
 * without that cause is rejected. Any other failure of the writer before it is rejected, also when it comes after the
 * step stopped, so whether a failure there is rejected may depend on whether it comes before the next write. A step
 * that needs to know that what it read was whole, must read to the end: then a failure of the writer before it makes
 * reading fail. A reader of {@link #outlet()} directly, as through a {@link PipeResource}, is not a step: if it closes
 * the outlet before the end, the failure that causes in the writer is rejected, unless the writer handles it, as
 * {@code ResourceUtils.createPipedResource} does.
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
     * Runs the consumer in another thread, reading this pipe's outlet and writing to the returned pipe. This pipe's
     * outlet is closed when the consumer returns or fails, also before the end, so this pipe's writer is not left
     * waiting for a reader. That is also done if the consumer cannot be started: then the failure to start it is given
     * to reject before the outlet is closed, and then thrown.
     */
    public Pipe andThen(String description, BiConsumer<PipedInputStream, PipedOutputStream> consumer) {
        Pipe newPipe = new Pipe(executor, description, reject);
        outlet.readByAStep();
        newPipe.start(() -> consumer.accept(outlet, newPipe.inlet), outlet);
        return newPipe;
    }

    /**
     * Runs the consumer in this thread, reading the outlet, and closes the outlet when it returns or fails, also before
     * the end. If it fails, the failure is given to reject before the outlet is closed, and then thrown.
     */
    public void andFinally(Consumer<PipedInputStream> consumer) {
        outlet.readByAStep();
        try {
            consumer.accept(outlet);
        } catch (RuntimeException | Error e) {
            // Before the outlet is closed. The failure that closing causes in the writer is not rejected.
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
                // Rejected before the input is closed. The failure that closing causes in the thread writing the input
                // is not rejected, since the input is read by a step. Closed also if reject throws: that thread could
                // else wait for a reader forever.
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
            if (isCausedByAStepThatClosedTheOutlet(t)) {
                // The step that read the outlet stopped, and has returned or failed by itself
                log.debug("Stopped, since the outlet was closed by the step that read it: {}", description, t);
            } else {
                // Before the inlet is closed: then the reader cannot reach the end without seeing the failure, and it
                // is rejected before any failure it causes further down a chain. Also an Error, as before, since the
                // thread has no one else to tell.
                outlet.fail(t);
                rejectQuietly(t);
            }
        } finally {
            // Also when the writer returned before the end of the input, so the thread writing the input is not left
            // waiting for a reader. After a failure is rejected, so it is rejected before any failure it causes there.
            closeQuietly(input);
            close();
        }
    }

    /**
     * Whether the writer failed since it wrote to the inlet after a step closed the outlet. Not if the failure only
     * came after, or the writer threw something else instead.
     */
    private boolean isCausedByAStepThatClosedTheOutlet(Throwable t) {
        Throwable cause = t;
        // Bounded, since a cause can be set to make a cycle
        for (int depth = 0; cause != null && depth < 100; depth++) {
            if (cause instanceof OutletClosedByStepException e && e.pipe == this) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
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
     * Closing it only flushes it. It is closed when the writer returns or fails. Writing to it after a step closed the
     * outlet fails with an {@link OutletClosedByStepException}.
     */
    private final class Inlet extends PipedOutputStream {

        @Override
        public void write(int b) throws IOException {
            try {
                super.write(b);
            } catch (IOException e) {
                throw explain(e);
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            try {
                super.write(b, off, len);
            } catch (IOException e) {
                throw explain(e);
            }
        }

        private IOException explain(IOException e) {
            // Set before the outlet is closed, so writing cannot fail since it was closed without this being set. Not
            // when the writer was interrupted while it waited for space: that is a failure of its own.
            return outlet.isClosedByStep() && !(e instanceof InterruptedIOException)
                ? new OutletClosedByStepException(Pipe.this, e)
                : e;
        }

        @Override
        public void close() throws IOException {
            flush();
        }

        private void closeAndSignalEnd() throws IOException {
            super.close();
        }
    }

    /**
     * Writing failed since the step that read the outlet closed it.
     */
    private static final class OutletClosedByStepException extends IOException {

        private final transient Pipe pipe;

        private OutletClosedByStepException(Pipe pipe, IOException cause) {
            super("The outlet of " + pipe.description + " was closed by the step that read it", cause);
            this.pipe = pipe;
        }
    }

    /**
     * Fails with an IOException where the end would have been, if the writer failed.
     */
    private static final class Outlet extends PipedInputStream {

        private final String description;
        private volatile @Nullable Throwable failure;
        private volatile boolean readByStep;
        private volatile boolean closedByStep;

        private Outlet(String description) {
            super(BUFFER_SIZE);
            this.description = description;
        }

        private void fail(Throwable t) {
            failure = t;
        }

        private void readByAStep() {
            readByStep = true;
        }

        private boolean isClosedByStep() {
            return closedByStep;
        }

        @Override
        public void close() throws IOException {
            if (readByStep) {
                closedByStep = true;
            }
            super.close();
            synchronized (this) {
                // Else a writer waiting for space only sees it is closed when it wakes by itself, after up to a second
                notifyAll();
            }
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
