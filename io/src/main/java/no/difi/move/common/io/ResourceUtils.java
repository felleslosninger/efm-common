package no.difi.move.common.io;

import lombok.experimental.UtilityClass;
import no.difi.move.common.io.pipe.Pipe;
import no.difi.move.common.io.pipe.PipeResource;
import no.difi.move.common.io.pipe.Plumber;
import no.difi.move.common.io.pipe.Reject;
import org.jspecify.annotations.NonNull;
import org.springframework.core.io.Resource;
import org.springframework.core.io.WritableResource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.util.StreamUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;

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
     * Closing the resource's input stream cancels the flux, also when it emits nothing more, so the writer does not
     * wait for it forever. The reader closing is not a failure, so nothing is given to reject for it, also when writing
     * or the flux fails because of it.
     */
    public Resource createPipedResource(Flux<DataBuffer> flux, Plumber plumber, Reject reject) {
        AtomicBoolean closedByReader = new AtomicBoolean();
        // Replays to a late subscriber, so the flux is cancelled also if the reader closes before the writer starts
        Sinks.One<Boolean> readerClosed = Sinks.one();
        Pipe pipe = plumber.pipe("Converting Flux<DataBuffer> to InputStream",
            inlet -> {
                try {
                    // Waits for the flux, also when it emits in other threads, and throws its failure, so the pipe can
                    // tell the reader. The pipe closes the inlet when this returns.
                    DataBufferUtils.write(flux.takeUntilOther(readerClosed.asMono())
                                // A buffer emitted while the flux is cancelled is released, not lost
                                .doOnDiscard(DataBuffer.class, DataBufferUtils::release), inlet)
                        .map(DataBufferUtils::release)
                        .blockLast();
                } catch (RuntimeException e) {
                    // Writing fails when the reader has closed, and cancelling may interrupt a thread the flux emits
                    // in. Neither is a failure: no one reads what is left.
                    if (!closedByReader.get()) {
                        throw e;
                    }
                }
            },
            reject);

        return new PipeResource(pipe, "Flux<DataBuffer> input") {

            @NonNull
            @Override
            public InputStream getInputStream() {
                return new FilterInputStream(super.getInputStream()) {

                    @Override
                    public void close() throws IOException {
                        // Before the stream is closed and the flux cancelled, so the writer sees it when they make it fail
                        closedByReader.set(true);
                        try {
                            super.close();
                        } finally {
                            readerClosed.tryEmitValue(true);
                        }
                    }
                };
            }
        };
    }
}
