package no.difi.move.common.dokumentpakking;

import lombok.Getter;
import lombok.SneakyThrows;
import no.difi.asic.AsicReader;
import no.difi.asic.AsicReaderFactory;
import no.difi.asic.SignerCertificateValidator;
import no.difi.commons.asic.jaxb.asic.AsicFile;
import no.difi.commons.asic.jaxb.asic.AsicManifest;
import no.difi.move.common.dokumentpakking.domain.Document;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.util.StreamUtils;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Reads an ASiC-E container. The XAdES or CAdES signature of the container is always verified. Who signed it is
 * checked by a {@link SignerCertificateValidator}: the one given to the call, or else the default of this parser.
 * <p>
 * A container whose signature is invalid, or whose signer is not accepted, fails with an
 * {@link IllegalStateException} when the signature entry in the container is read. That is normally at the end of the
 * container, after all files have been given to the listener or the resource factory, but the sender decides the order:
 * they may have received none, some or all files. Do not use the files before {@code parse} has returned, and clean up
 * what the listener or the resource factory created if {@code parse} throws.
 */
public class AsicParser {

    private final SignerCertificateValidator defaultSignerCertificateValidator;

    /**
     * A parser that accepts any signer whose signature is valid ({@link SignerCertificateValidator#ACCEPT_ALL}).
     */
    public AsicParser() {
        this(SignerCertificateValidator.ACCEPT_ALL);
    }

    /**
     * @param defaultSignerCertificateValidator decides which signers are accepted when a call gives no validator; not
     *                                          null
     */
    public AsicParser(SignerCertificateValidator defaultSignerCertificateValidator) {
        this.defaultSignerCertificateValidator = Objects.requireNonNull(defaultSignerCertificateValidator,
            "defaultSignerCertificateValidator");
    }

    public List<Document> parse(Resource asic) {
        return parse(asic, this::getByteArrayResource);
    }

    @SneakyThrows
    private ByteArrayResource getByteArrayResource(InputStream attachmentStream) {
        return new ByteArrayResource(StreamUtils.copyToByteArray(attachmentStream));
    }

    public List<Document> parse(Resource asic, Function<InputStream, Resource> resourceFactory) {
        return parse(asic, resourceFactory, defaultSignerCertificateValidator);
    }

    /**
     * The resource factory is called for each file before the signer is checked. If {@code parse} throws, clean up the
     * resources it created, e.g. temporary files.
     *
     * @param signerCertificateValidator decides which signers are accepted, e.g. only the expected sender; not null
     */
    public List<Document> parse(Resource asic, Function<InputStream, Resource> resourceFactory,
                                SignerCertificateValidator signerCertificateValidator) {
        OurListener listener = new OurListener(resourceFactory);
        parse(asic, listener, signerCertificateValidator);
        return listener.getDocuments();
    }

    public void parse(Resource asic, Listener listener) {
        parse(asic, listener, defaultSignerCertificateValidator);
    }

    /**
     * @param signerCertificateValidator decides which signers are accepted, e.g. only the expected sender; not null
     */
    @SneakyThrows
    public void parse(Resource asic, Listener listener, SignerCertificateValidator signerCertificateValidator) {
        AsicReaderFactory asicReaderFactory = AsicReaderFactory.newFactory()
            .setSignerCertificateValidator(signerCertificateValidator);
        try (InputStream inputStream = asic.getInputStream()) {
            try (AsicReader asicReader = asicReaderFactory.open(inputStream)) {

                String filename;

                while ((filename = asicReader.getNextFile()) != null) {
                    try (InputStream is = asicReader.inputStream()) {
                        listener.onFile(filename, is);
                    }
                }

                listener.onManifest(asicReader.getAsicManifest());
            }
        }
    }

    public interface Listener {

        /**
         * Called for each file, before the signer of the container is checked. Read the stream to the end, or the
         * container fails with a digest mismatch. Do not use the file before {@code parse} has returned.
         */
        void onFile(String filename, InputStream inputStream);

        /**
         * Called after all files, when the signature has been verified and the signer accepted.
         */
        default void onManifest(AsicManifest asicManifest) {
        }
    }

    private static class OurListener implements Listener {

        private final List<InternalDocument> internalDocuments = new ArrayList<>();
        @Getter
        private List<Document> documents;
        private final Function<InputStream, Resource> resourceFactory;

        private OurListener(Function<InputStream, Resource> resourceFactory) {
            this.resourceFactory = resourceFactory;
        }

        @Override
        public void onFile(String filename, InputStream inputStream) {
            internalDocuments.add(new InternalDocument(filename, resourceFactory.apply(inputStream)));
        }

        @Override
        public void onManifest(AsicManifest asicManifest) {
            Map<String, AsicFile> fileMap = asicManifest.getFile().stream().collect(Collectors.toMap(AsicFile::getName, Function.identity()));
            documents = internalDocuments.stream().map(p ->
                    Document.builder()
                        .filename(p.filename())
                        .resource(p.resource())
                        .mimeType(fileMap.get(p.filename()).getMimetype())
                        .build())
                .toList();
        }
    }

    private record InternalDocument(String filename, Resource resource) {
    }
}
