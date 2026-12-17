package no.difi.move.common.io.pipe;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PromiseMakerTest {

    private final SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor();
    private final RecordingTransactionManager transactionManager = new RecordingTransactionManager();
    private final PromiseMaker promiseMaker = new PromiseMaker(executor, provider(new TransactionTemplate(transactionManager)));

    @Test
    void commitsWhenTheActionSucceeds() {
        String result = promiseMaker.promise(reject -> "done").await();

        assertThat(result).isEqualTo("done");
        assertThat(transactionManager.outcomes).containsExactly("commit");
    }

    @Test
    void rollsBackWhenTheActionThrows() {
        IllegalStateException failure = new IllegalStateException("failed");
        Promise<Object> promise = promiseMaker.promise(reject -> {
            throw failure;
        });

        assertThatThrownBy(promise::await).isInstanceOf(PromiseRuntimeException.class).hasCause(failure);
        assertThat(transactionManager.outcomes).containsExactly("rollback");
    }

    @Test
    void rollsBackWhenTheActionRejectsAndReturns() {
        IllegalStateException failure = new IllegalStateException("failed");
        Promise<String> promise = promiseMaker.promise(reject -> {
            reject.reject(failure);
            return "stored anyway";
        });

        assertThatThrownBy(promise::await).isInstanceOf(PromiseRuntimeException.class).hasCause(failure);
        assertThat(transactionManager.outcomes).containsExactly("rollback");
    }

    @Test
    void rollsBackWhenTheActionRejectsWithoutACause() {
        Promise<String> promise = promiseMaker.promise(reject -> {
            reject.reject(null);
            return "stored anyway";
        });

        assertThatThrownBy(promise::await).isInstanceOf(PromiseRuntimeException.class);
        assertThat(transactionManager.outcomes).containsExactly("rollback");
    }

    @Test
    void doesNotCommitWhatWasReadFromAPipeWhoseWriterFailed() {
        IllegalStateException failure = new IllegalStateException("download broken off");
        List<String> stored = new CopyOnWriteArrayList<>();
        Promise<Object> promise = promiseMaker.promise(reject -> {
            Pipe pipe = Pipe.of(executor, "download", inlet -> {
                write(inlet, "the first half");
                throw failure;
            }, reject);
            try (InputStream outlet = pipe.outlet()) {
                stored.add(new String(outlet.readAllBytes(), UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return null;
        });

        assertThatThrownBy(promise::await).isInstanceOf(PromiseRuntimeException.class).hasCause(failure);
        assertThat(stored).isEmpty();
        assertThat(transactionManager.outcomes).containsExactly("rollback");
    }

    @Test
    void doesNotCommitWhenTheActionIgnoresThatReadingThePipeFailed() {
        IllegalStateException failure = new IllegalStateException("download broken off");
        Promise<Object> promise = promiseMaker.promise(reject -> {
            Pipe pipe = Pipe.of(executor, "download", inlet -> {
                write(inlet, "the first half");
                throw failure;
            }, reject);
            try (InputStream outlet = pipe.outlet()) {
                outlet.readAllBytes();
            } catch (IOException e) {
                // Ignored, as some readers do
            }
            return null;
        });

        assertThatThrownBy(promise::await).isInstanceOf(PromiseRuntimeException.class).hasCause(failure);
        assertThat(transactionManager.outcomes).containsExactly("rollback");
    }

    @Test
    void worksWithoutATransactionTemplate() {
        PromiseMaker withoutTransactions = new PromiseMaker(executor, provider(null));
        IllegalStateException failure = new IllegalStateException("failed");

        assertThat(withoutTransactions.promise(reject -> "done").await()).isEqualTo("done");
        Promise<String> rejected = withoutTransactions.promise(reject -> {
            reject.reject(failure);
            return "ignored";
        });
        assertThatThrownBy(rejected::await).isInstanceOf(PromiseRuntimeException.class).hasCause(failure);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<TransactionTemplate> provider(TransactionTemplate transactionTemplate) {
        ObjectProvider<TransactionTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(transactionTemplate);
        return provider;
    }

    private static void write(OutputStream output, String text) {
        try {
            output.write(text.getBytes(UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static class RecordingTransactionManager extends AbstractPlatformTransactionManager {

        private final List<String> outcomes = new CopyOnWriteArrayList<>();

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            // Nothing to begin
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            outcomes.add("commit");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            outcomes.add("rollback");
        }
    }
}
