package no.difi.move.common.io.pipe;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.TaskExecutor;
import org.springframework.lang.Nullable;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Makes promises that run their action in a transaction, if there is a {@link TransactionTemplate}.
 * <p>
 * The transaction is rolled back if the action throws, and also if anything was given to reject before the action
 * returned, such as a failure in a {@link Pipe} the action read from. Then {@link Promise#await()} throws, so what the
 * action stored is not committed while the caller is told that it failed.
 * <p>
 * A failure given to reject after the action has returned cannot roll it back. An action that stores what it reads
 * from a pipe should therefore read it to the end first: then a failure in the pipe's writer has been rejected, and
 * reading has failed. If the task executor runs the action in a thread that already has a transaction, the action takes
 * part in it, and a rollback marks that transaction as rollback-only.
 */
public class PromiseMaker {

    private final TaskExecutor taskExecutor;
    private final TransactionTemplate transactionTemplate;

    public PromiseMaker(TaskExecutor taskExecutor, ObjectProvider<TransactionTemplate> transactionTemplateObjectProvider) {
        this.taskExecutor = taskExecutor;
        this.transactionTemplate = transactionTemplateObjectProvider.getIfAvailable();
    }

    public <T> Promise<T> promise(Function<Reject, T> action) {
        return new Promise<>((resolve, reject) -> {
            try {
                T result = getExecute(action, reject);
                resolve.resolve(result);
            } catch (Exception e) {
                reject.reject(e);
            }
        }, taskExecutor);
    }

    @Nullable
    private <T> T getExecute(Function<Reject, T> action, Reject reject) {
        if (transactionTemplate == null) {
            return action.apply(reject);
        }
        AtomicBoolean rejected = new AtomicBoolean();
        Reject recordingReject = t -> {
            rejected.set(true);
            reject.reject(t);
        };
        return transactionTemplate.execute(status -> {
            T result;
            try {
                result = action.apply(recordingReject);
            } catch (RuntimeException | Error e) {
                // Before the rollback, so that this is the failure the promise reports, and not one that the action
                // caused in a pipe's writer when it stopped reading
                reject.reject(e);
                throw e;
            }
            if (rejected.get()) {
                // The promise is rejected, so await() throws: what the action stored must not be committed
                status.setRollbackOnly();
            }
            return result;
        });
    }
}
