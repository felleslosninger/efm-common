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
 * A container whose signer is not accepted fails with an {@link IllegalStateException} when the end of the container
 * is reached, after the files have been given to the listener. Do not use the files before {@code parse} has returned.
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
     * @param defaultSignerCertificateValidator decides which signers are accepted when a call gives no validator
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
     * @param signerCertificateValidator decides which signers are accepted, e.g. only the expected sender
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
     * @param signerCertificateValidator decides which signers are accepted, e.g. only the expected sender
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

        void onFile(String filename, InputStream inputStream);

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
