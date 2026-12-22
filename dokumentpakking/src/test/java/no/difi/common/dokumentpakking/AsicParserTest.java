package no.difi.common.dokumentpakking;

import no.difi.asic.SignatureMethod;
import no.difi.asic.SignerCertificateValidator;
import no.difi.commons.asic.jaxb.asic.AsicManifest;
import no.difi.move.common.cert.KeystoreHelper;
import no.difi.move.common.config.KeystoreProperties;
import no.difi.move.common.dokumentpakking.AsicParser;
import no.difi.move.common.dokumentpakking.CreateAsice;
import no.difi.move.common.dokumentpakking.domain.Document;
import no.difi.move.common.dokumentpakking.domain.Manifest;
import no.difi.move.common.io.ResourceUtils;
import no.difi.move.common.io.WritableByteArrayResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.security.util.InMemoryResource;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class AsicParserTest {

    private final KeystoreHelper keystoreA = keystoreHelper("c1");
    private final KeystoreHelper keystoreB = keystoreHelper("c2");
    private final X509Certificate certA = keystoreA.getX509Certificate();
    private final X509Certificate certB = keystoreB.getX509Certificate();

    private final AsicParser asicParser = new AsicParser();

    @ParameterizedTest
    @EnumSource(SignatureMethod.class)
    void acceptsSignerWithoutValidator(SignatureMethod signatureMethod) {
        Resource asic = createAsice(signatureMethod, keystoreA);

        assertDocuments(asicParser.parse(asic));
    }

    @ParameterizedTest
    @EnumSource(SignatureMethod.class)
    void acceptsExpectedSignerWithListener(SignatureMethod signatureMethod) {
        Resource asic = createAsice(signatureMethod, keystoreA);
        List<String> filenames = new ArrayList<>();

        asicParser.parse(asic, (filename, inputStream) -> {
            toResource(inputStream);
            filenames.add(filename);
        }, SignerCertificateValidator.acceptOnly(certA));

        assertThat(filenames).containsExactly("manifest.xml", "test.txt");
    }

    @ParameterizedTest
    @EnumSource(SignatureMethod.class)
    void acceptsExpectedSignerWithResourceFactory(SignatureMethod signatureMethod) {
        Resource asic = createAsice(signatureMethod, keystoreA);

        assertDocuments(asicParser.parse(asic, AsicParserTest::toResource, SignerCertificateValidator.acceptOnly(certA)));
    }

    @ParameterizedTest
    @EnumSource(SignatureMethod.class)
    void rejectsOtherSignerWithListener(SignatureMethod signatureMethod) {
        Resource asic = createAsice(signatureMethod, keystoreA);
        SignerCertificateValidator onlyB = SignerCertificateValidator.acceptOnly(certB);
        RecordingListener listener = new RecordingListener();

        assertThatThrownBy(() -> asicParser.parse(asic, listener, onlyB))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("is not accepted");
        // CreateAsice writes the signature last, so the files reach the listener before the signer is rejected.
        assertThat(listener.filenames).containsExactly("manifest.xml", "test.txt");
        assertThat(listener.manifestReceived).isFalse();
    }

    @ParameterizedTest
    @EnumSource(SignatureMethod.class)
    void existingCallsWithoutValidatorStillWork(SignatureMethod signatureMethod) {
        Resource asic = createAsice(signatureMethod, keystoreA);
        List<String> filenames = new ArrayList<>();

        asicParser.parse(asic, (filename, inputStream) -> {
            toResource(inputStream);
            filenames.add(filename);
        });

        assertThat(filenames).containsExactly("manifest.xml", "test.txt");
        assertDocuments(asicParser.parse(asic, AsicParserTest::toResource));
        // A one-argument lambda must still resolve to the resource factory, so no parse(asic, validator) overload.
        assertDocuments(asicParser.parse(asic, inputStream -> toResource(inputStream)));
    }

    @ParameterizedTest
    @EnumSource(SignatureMethod.class)
    void rejectsOtherSignerWithResourceFactory(SignatureMethod signatureMethod) {
        Resource asic = createAsice(signatureMethod, keystoreA);
        SignerCertificateValidator onlyB = SignerCertificateValidator.acceptOnly(certB);

        assertThatThrownBy(() -> asicParser.parse(asic, AsicParserTest::toResource, onlyB))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("is not accepted");
    }

    @ParameterizedTest
    @EnumSource(SignatureMethod.class)
    void usesDefaultValidatorOfParser(SignatureMethod signatureMethod) {
        Resource asic = createAsice(signatureMethod, keystoreA);

        assertDocuments(new AsicParser(SignerCertificateValidator.acceptOnly(certA)).parse(asic));
        AsicParser onlyB = new AsicParser(SignerCertificateValidator.acceptOnly(certB));
        assertThatThrownBy(() -> onlyB.parse(asic))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("is not accepted");
    }

    @ParameterizedTest
    @EnumSource(SignatureMethod.class)
    void validatorOfCallOverridesDefaultValidator(SignatureMethod signatureMethod) {
        Resource asic = createAsice(signatureMethod, keystoreA);
        AsicParser onlyB = new AsicParser(SignerCertificateValidator.acceptOnly(certB));

        assertDocuments(onlyB.parse(asic, AsicParserTest::toResource, SignerCertificateValidator.ACCEPT_ALL));
        AsicParser onlyA = new AsicParser(SignerCertificateValidator.acceptOnly(certA));
        SignerCertificateValidator onlyBForCall = SignerCertificateValidator.acceptOnly(certB);
        assertThatThrownBy(() -> onlyA.parse(asic, AsicParserTest::toResource, onlyBForCall))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("is not accepted");
    }

    @Test
    void rejectsNullValidator() {
        Resource asic = createAsice(SignatureMethod.XAdES, keystoreA);
        RecordingListener listener = new RecordingListener();

        assertThatThrownBy(() -> new AsicParser(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("ignerCertificateValidator");
        assertThatThrownBy(() -> asicParser.parse(asic, listener, null))
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("ignerCertificateValidator");
        assertThatThrownBy(() -> asicParser.parse(asic, AsicParserTest::toResource, null))
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("ignerCertificateValidator");
        assertThat(listener.filenames).isEmpty();
    }

    private static class RecordingListener implements AsicParser.Listener {

        private final List<String> filenames = new ArrayList<>();
        private boolean manifestReceived;

        @Override
        public void onFile(String filename, InputStream inputStream) {
            toResource(inputStream);
            filenames.add(filename);
        }

        @Override
        public void onManifest(AsicManifest asicManifest) {
            manifestReceived = true;
        }
    }

    private static Resource createAsice(SignatureMethod signatureMethod, KeystoreHelper signer) {
        WritableByteArrayResource asic = new WritableByteArrayResource();
        new CreateAsice(null).createAsice(CreateAsice.Input.builder()
            .signatureMethod(signatureMethod)
            .manifest(Manifest.builder()
                .mimeType(MediaType.TEXT_PLAIN)
                .resource(new InMemoryResource("This is the manifest"))
                .build())
            .documents(Stream.of(Document.builder()
                .filename("test.txt")
                .mimeType(MediaType.TEXT_PLAIN)
                .resource(new InMemoryResource("This is a test"))
                .build()))
            .signatureHelper(signer.getSignatureHelper())
            .build(), asic);
        return asic;
    }

    private static Resource toResource(InputStream inputStream) {
        try {
            return new ByteArrayResource(StreamUtils.copyToByteArray(inputStream));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void assertDocuments(List<Document> documents) {
        assertThat(documents)
            .extracting(Document::getFilename, p -> ResourceUtils.toString(p.getResource(), StandardCharsets.UTF_8))
            .containsExactly(
                tuple("manifest.xml", "This is the manifest"),
                tuple("test.txt", "This is a test")
            );
    }

    private static KeystoreHelper keystoreHelper(String alias) {
        return new KeystoreHelper(new KeystoreProperties()
            .setPath(new ClassPathResource(alias + ".p12"))
            .setAlias(alias)
            .setPassword("changeit"));
    }
}
