package no.difi.move.common.io;

import lombok.experimental.UtilityClass;
import no.difi.move.common.io.pipe.Pipe;
import no.difi.move.common.io.pipe.PipeResource;
import no.difi.move.common.io.pipe.Plumber;
import no.difi.move.common.io.pipe.Reject;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Subscription;
import org.springframework.core.io.Resource;
import org.springframework.core.io.WritableResource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.util.StreamUtils;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

@UtilityClass
@SuppressWarnings("unused")
public class ResourceUtils {

    public byte[] toByteArray(Resource resource) {
        try (InputStream inputStream = resource.getInputStream()) {
            return StreamUtils.copyToByteArray(inputStream);
        } catch (IOException e) {
            throw new IllegalStateException(String.format("Couldn't create byte[] out of resource: %s", resource), e);
        }
    }

    public String toString(Resource resource, Charset charset) {
        try (InputStream inputStream = resource.getInputStream()) {
            return StreamUtils.copyToString(inputStream, charset);
        } catch (IOException e) {
            throw new IllegalStateException(String.format("Couldn't create String out of resource: %s", resource), e);
        }
    }

    public void deleteFileIfItExists(Resource resource) {
        if (resource.isFile() && resource.exists()) {
            try {
                Files.delete(resource.getFile().toPath());
            } catch (IOException e) {
                throw new IllegalStateException(String.format("Could not delete file: %s", resource), e);
            }
        }
    }

    public int copy(Resource resource, OutputStream outputStream) {
        try (InputStream inputStream = resource.getInputStream()) {
            return StreamUtils.copy(inputStream, outputStream);
        } catch (IOException e) {
            throw new IllegalStateException(String.format("Could not copy %s", resource), e);
        }
    }

    public int copy(InputStream inputStream, WritableResource writableResource) {
        try (OutputStream outputStream = writableResource.getOutputStream()) {
            return StreamUtils.copy(inputStream, outputStream);
        } catch (IOException e) {
            throw new IllegalStateException(String.format("Could not copy to %s", writableResource), e);
        }
    }

    public int copy(Resource resource, WritableResource writableResource) {
        try (InputStream inputStream = resource.getInputStream()) {
            return copy(inputStream, writableResource);
        } catch (IOException e) {
            throw new IllegalStateException(String.format("Could not copy %s", resource), e);
        }
    }

    public void copy(Flux<DataBuffer> flux, WritableResource writableResource) {
        try (OutputStream os = writableResource.getOutputStream()) {
            DataBufferUtils.write(flux, os)
                .map(DataBufferUtils::release)
                .blockLast();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Returns what the flux emits, written by another thread. If the flux fails, or writing fails, the failure is given
     * to reject, and reading the resource to the end fails with it as the cause. The plumber's task executor must not
     * run on a non-blocking Reactor thread, since the writer blocks until the flux is done.
     * <p>
     * What the flux emits is written by the plumber's thread, not by the threads the flux emits in, so a full pipe does
     * not block the thread the flux emits in.
     * <p>
     * Closing the resource's input stream cancels the flux, also when it emits nothing more, so the writer does not
     * wait for it forever, and releases the buffers not written. The reader closing is not a failure, so nothing is
     * given to reject for it, also when writing or the flux fails because of it.
     */
    public Resource createPipedResource(Flux<DataBuffer> flux, Plumber plumber, Reject reject) {
        DataBufferWriter writer = new DataBufferWriter();
        Pipe pipe = plumber.pipe("Converting Flux<DataBuffer> to InputStream",
            // Waits for the flux, also when it emits in other threads, and throws its failure, so the pipe can tell
            // the reader. The pipe closes the inlet when this returns.
            inlet -> writer.write(flux, inlet),
            reject);

        return new PipeResource(pipe, "Flux<DataBuffer> input") {

            @NonNull
            @Override
            public InputStream getInputStream() {
                return new FilterInputStream(super.getInputStream()) {

                    @Override
                    public void close() throws IOException {
                        // Before the stream is closed, so the writer sees it when that makes writing fail
                        writer.readerClosing();
                        try {
                            super.close();
                        } finally {
                            writer.readerClosed();
                        }
                    }
                };
            }
        };
    }

    /**
     * Writes what a flux emits in the thread that calls {@link #write}. A {@link java.io.PipedInputStream} takes the
     * thread that wrote last for the writer, and reading fails with "Write end dead" when that thread is gone, as the
     * thread a flux emits in may be between two buffers. Writing in the thread a flux emits in would also block it while
     * the pipe is full, and that may be an event loop.
     * <p>
     * A synchronous flux emits in the thread that calls {@link #write}, while it subscribes or requests. What it emits
     * is written at once, as it is emitted, since the flux may wait for the reader to read it before it returns.
     */
    private static final class DataBufferWriter extends BaseSubscriber<DataBuffer> {

        private static final Object COMPLETE = new Object();
        private static final Object READER_CLOSED = new Object();

        private final BlockingQueue<Object> signals = new LinkedBlockingQueue<>();
        private volatile boolean closedByReader;
        private volatile boolean stopped;
        private volatile @Nullable Thread writerThread;
        private @Nullable OutputStream output;

        /**
         * Waits for the flux and writes what it emits, until it completes or fails, writing fails, or the reader
         * closes. Throws the failure, unless the reader has closed: then no one reads what is left.
         */
        private void write(Flux<DataBuffer> flux, OutputStream output) {
            this.output = output;
            writerThread = Thread.currentThread();
            try {
                // One buffer is requested at a time, after the one before is written, so a flux that emits in this
                // thread can wait for the reader to read it.
                flux.doOnDiscard(DataBuffer.class, DataBufferUtils::release).subscribe(this);
                while (true) {
                    Object signal = take();
                    if (signal == COMPLETE || signal == READER_CLOSED) {
                        return;
                    }
                    if (signal instanceof Failure failure) {
                        if (closedByReader) {
                            return;
                        }
                        // As it is, so the reader and reject get the failure of the flux itself, also when checked
                        throw DataBufferWriter.<RuntimeException>sneakyThrow(failure.failure());
                    }
                    if (!write((DataBuffer) signal, output)) {
                        return;
                    }
                    request(1);
                }
            } catch (RuntimeException e) {
                // Like being interrupted while waiting: no one reads what is left
                if (!closedByReader) {
                    throw e;
                }
            } finally {
                // Also when writing failed or the thread was interrupted. Set before the buffers left are released,
                // so a buffer emitted after is released by hookOnNext.
                stopped = true;
                cancel();
                releaseBuffers();
            }
        }

        private void readerClosing() {
            closedByReader = true;
        }

        private void readerClosed() {
            // Here, not only by the writer: a synchronous flux may be waiting to be cancelled in the writer's thread,
            // while it subscribes or requests. If the flux has not been subscribed to yet, it is cancelled when it is.
            cancel();
            // Wakes the writer also when the flux emits nothing more
            signals.add(READER_CLOSED);
        }

        private Object take() {
            try {
                return signals.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new UncheckedIOException(new InterruptedIOException("Interrupted while waiting for the flux"));
            }
        }

        /**
         * Returns false if writing failed since the reader has closed.
         */
        private boolean write(DataBuffer buffer, OutputStream output) {
            try {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                output.write(bytes);
                return true;
            } catch (IOException e) {
                if (closedByReader) {
                    return false;
                }
                throw new UncheckedIOException(e);
            } finally {
                DataBufferUtils.release(buffer);
            }
        }

        private void releaseBuffers() {
            Object signal;
            while ((signal = signals.poll()) != null) {
                if (signal instanceof DataBuffer buffer) {
                    DataBufferUtils.release(buffer);
                }
            }
        }

        @Override
        protected void hookOnSubscribe(Subscription subscription) {
            subscription.request(1);
        }

        @Override
        protected void hookOnNext(DataBuffer buffer) {
            OutputStream out = output;
            if (Thread.currentThread() == writerThread && out != null && !stopped) {
                // Emitted while the writer subscribes or requests, so it cannot take it from the queue before the flux
                // returns. Nothing else is queued, since only one buffer is requested at a time. A failure to write
                // fails the flux, and comes to the writer through hookOnError.
                if (write(buffer, out)) {
                    request(1);
                } else {
                    cancel();
                }
                return;
            }
            signals.add(buffer);
            if (stopped) {
                releaseBuffers();
            }
        }

        @Override
        protected void hookOnComplete() {
            signals.add(COMPLETE);
        }

        @Override
        protected void hookOnError(Throwable throwable) {
            signals.add(new Failure(throwable));
        }

        @SuppressWarnings("unchecked")
        private static <T extends Throwable> T sneakyThrow(Throwable t) throws T {
            throw (T) t;
        }

        private record Failure(Throwable failure) {
        }
    }
}
