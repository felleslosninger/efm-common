package no.difi.move.common.dokumentpakking;

import no.difi.asic.SignatureMethod;
import no.difi.move.common.cert.KeystoreHelper;
import no.difi.move.common.config.KeystoreProperties;
import no.difi.move.common.dokumentpakking.domain.Document;
import no.difi.move.common.io.WritableByteArrayResource;
import no.difi.move.common.io.pipe.Plumber;
import no.difi.move.common.io.pipe.PromiseMaker;
import no.difi.move.common.io.pipe.Reject;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.WritableResource;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.Security;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// Reading a pipe can wait forever when something is wrong
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CreateCMSEncryptedAsiceFailureTest {

    // More than the 32 KiB a pipe holds, and random, so the ASiC-E does not compress to less
    private static final byte[] LARGE = new byte[256 * 1024];

    private static KeystoreHelper sender;
    private static KeystoreHelper receiver;

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final List<Throwable> rejected = new CopyOnWriteArrayList<>();
    private final Reject reject = rejected::add;

    @BeforeAll
    static void beforeAll() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        new Random(42).nextBytes(LARGE);
        sender = keystoreHelper("c1");
        receiver = keystoreHelper("c2");
    }

    @AfterEach
    void shutdown() {
        executor.shutdownNow();
    }

    @Test
    void theAsiceWriterIsNotLeftWaitingWhenEncryptingFailsBeforeReading() throws Exception {
        Resource encrypted = target(executor::execute).createCmsEncryptedAsice(input(unusableCertificate(), large()), reject);

        assertThatThrownBy(() -> readAll(encrypted))
            .isInstanceOf(IOException.class)
            .isNotInstanceOf(EOFException.class)
            .rootCause().isInstanceOf(CertificateEncodingException.class);
        assertAllThreadsFinish();
        // The ASiC-E writer failing when the step it was read by stopped, is not rejected
        assertThat(rejected).singleElement()
            .satisfies(t -> assertThat(t).rootCause().isInstanceOf(CertificateEncodingException.class));
    }

    @Test
    void theAsiceWriterIsNotLeftWaitingWhenEncryptingCannotBeStarted() throws Exception {
        RejectedExecutionException full = new RejectedExecutionException("full");
        AtomicInteger started = new AtomicInteger();
        // Runs the ASiC-E writer, but not the encrypting
        TaskExecutor secondFails = task -> {
            if (started.incrementAndGet() > 1) {
                throw full;
            }
            executor.execute(task);
        };
        CreateCMSEncryptedAsice target = target(secondFails);
        CreateCMSEncryptedAsice.Input input = input(receiver.getX509Certificate(), large());

        Throwable thrown = catchThrowable(() -> target.createCmsEncryptedAsice(input, reject));

        assertThat(thrown).isSameAs(full);
        assertAllThreadsFinish();
        assertThat(rejected).containsExactly(full);
    }

    @Test
    void theAsiceWriterIsNotLeftWaitingWhenEncryptingToAWritableResourceFailsBeforeReading() throws Exception {
        CreateCMSEncryptedAsice target = target(executor::execute);
        CreateCMSEncryptedAsice.Input input = input(unusableCertificate(), large());
        WritableByteArrayResource output = new WritableByteArrayResource();

        assertThatThrownBy(() -> target.createCmsEncryptedAsice(input, output))
            .rootCause().isInstanceOf(CertificateEncodingException.class);
        assertAllThreadsFinish();
    }

    @Test
    void encryptingToAWritableResourceFailsWithTheFailureToWriteIt() throws Exception {
        IOException failure = new IOException("the output failed");
        CreateCMSEncryptedAsice target = target(executor::execute);
        CreateCMSEncryptedAsice.Input input = input(receiver.getX509Certificate(), large());

        assertThatThrownBy(() -> target.createCmsEncryptedAsice(input, failingAfterWriting(64 * 1024, failure)))
            .rootCause().isSameAs(failure);
        assertAllThreadsFinish();
    }

    @Test
    void onlyTheFailureOfEncryptingIsRejectedWhenItFailsWhileReading() throws Exception {
        Resource encrypted = target(executor::execute)
            .createCmsEncryptedAsice(input(receiver.getX509Certificate(), large()), reject);

        // Encrypting then fails writing, while it is reading the ASiC-E, and closes it
        try (InputStream inputStream = encrypted.getInputStream()) {
            assertThat(inputStream.read()).isNotNegative();
        }

        assertAllThreadsFinish();
        // Not also the failure that closing the ASiC-E causes in its writer, which could else come first
        assertThat(rejected).singleElement()
            .satisfies(t -> assertThat(t).hasMessageStartingWith("Couldn't create Cryptographic Message Syntax"));
    }

    @Test
    void readingTheEncryptedAsiceFailsWithTheFailureOfADocument() throws Exception {
        IOException failure = new IOException("the document failed");
        Resource encrypted = target(executor::execute)
            .createCmsEncryptedAsice(input(receiver.getX509Certificate(), failingAfter(LARGE.length, failure)), reject);

        assertThatThrownBy(() -> readAll(encrypted))
            .isInstanceOf(IOException.class)
            .isNotInstanceOf(EOFException.class)
            .rootCause().isSameAs(failure);
        assertAllThreadsFinish();
        assertThat(rejected.getFirst()).rootCause().isSameAs(failure);
    }

    @Test
    void encryptingToAWritableResourceFailsWithTheFailureOfADocument() throws Exception {
        IOException failure = new IOException("the document failed");
        CreateCMSEncryptedAsice target = target(executor::execute);
        CreateCMSEncryptedAsice.Input input = input(receiver.getX509Certificate(), failingAfter(LARGE.length, failure));
        WritableByteArrayResource output = new WritableByteArrayResource();

        assertThatThrownBy(() -> target.createCmsEncryptedAsice(input, output))
            .rootCause().isSameAs(failure);
        assertAllThreadsFinish();
    }

    private void assertAllThreadsFinish() throws InterruptedException {
        executor.shutdown();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS))
            .as("all threads, also the one writing the ASiC-E, finish")
            .isTrue();
    }

    @SuppressWarnings("unchecked")
    private static CreateCMSEncryptedAsice target(TaskExecutor taskExecutor) {
        Plumber plumber = new Plumber(taskExecutor);
        ObjectProvider<TransactionTemplate> noTransactions = mock(ObjectProvider.class);
        return new CreateCMSEncryptedAsice(
            new PromiseMaker(taskExecutor, noTransactions),
            new CreateAsice(plumber),
            new CreateCMSDocument(plumber));
    }

    private static CreateCMSEncryptedAsice.Input input(X509Certificate certificate, Resource document) {
        return CreateCMSEncryptedAsice.Input.builder()
            .signatureMethod(SignatureMethod.CAdES)
            .keyEncryptionScheme(CmsAlgorithm.RSAES_OAEP)
            .documents(Stream.of(Document.builder()
                .filename("large.bin")
                .mimeType(MediaType.APPLICATION_OCTET_STREAM)
                .resource(document)
                .build()))
            .certificate(certificate)
            .signatureHelper(sender.getSignatureHelper())
            .build();
    }

    private static Resource large() {
        return new ByteArrayResource(LARGE);
    }

    /**
     * Gives the bytes it has, and then fails where the end would have been.
     */
    private static Resource failingAfter(int length, IOException failure) {
        return new AbstractResource() {
            @Override
            public String getDescription() {
                return "failing document";
            }

            @Override
            public InputStream getInputStream() {
                return new FilterInputStream(new ByteArrayInputStream(LARGE, 0, length)) {
                    @Override
                    public int read() throws IOException {
                        return failIfEnd(super.read());
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        return failIfEnd(super.read(b, off, len));
                    }

                    private int failIfEnd(int result) throws IOException {
                        if (result < 0) {
                            throw failure;
                        }
                        return result;
                    }
                };
            }
        };
    }

    /**
     * Takes the bytes it has room for, and then fails.
     */
    private static WritableResource failingAfterWriting(int room, IOException failure) {
        return new WritableByteArrayResource() {
            @Override
            public OutputStream getOutputStream() {
                return new OutputStream() {
                    private int written;

                    @Override
                    public void write(int b) throws IOException {
                        write(new byte[]{(byte) b}, 0, 1);
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        written += len;
                        if (written > room) {
                            throw failure;
                        }
                    }
                };
            }
        };
    }

    private static X509Certificate unusableCertificate() throws CertificateEncodingException {
        X509Certificate certificate = mock(X509Certificate.class);
        when(certificate.getEncoded()).thenThrow(new CertificateEncodingException("unusable"));
        return certificate;
    }

    private static void readAll(Resource resource) throws IOException {
        try (InputStream inputStream = resource.getInputStream()) {
            inputStream.transferTo(OutputStream.nullOutputStream());
        }
    }

    private static KeystoreHelper keystoreHelper(String alias) {
        return new KeystoreHelper(new KeystoreProperties()
            .setPath(new ClassPathResource(alias + ".p12"))
            .setAlias(alias)
            .setPassword("changeit"));
    }
}
