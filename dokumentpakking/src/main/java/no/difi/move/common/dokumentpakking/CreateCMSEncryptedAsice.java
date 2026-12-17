package no.difi.move.common.dokumentpakking;

import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import no.difi.asic.SignatureHelper;
import no.difi.asic.SignatureMethod;
import no.difi.move.common.dokumentpakking.domain.AsicEAttachable;
import no.difi.move.common.dokumentpakking.domain.Manifest;
import no.difi.move.common.io.OutputStreamResource;
import no.difi.move.common.io.pipe.Pipe;
import no.difi.move.common.io.pipe.PipeResource;
import no.difi.move.common.io.pipe.PromiseMaker;
import no.difi.move.common.io.pipe.Reject;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.cms.CMSAlgorithm;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.WritableResource;

import java.io.InputStream;
import java.security.cert.X509Certificate;
import java.util.stream.Stream;

@Slf4j
@SuppressWarnings("unused")
@RequiredArgsConstructor
public class CreateCMSEncryptedAsice {

    private static final String ASIC_DESCRIPTION = "ASiC-E";

    private final PromiseMaker promiseMaker;
    private final CreateAsice createASiCE;
    private final CreateCMSDocument createCMS;

    /**
     * Encrypts the ASiC-E as a step of the pipe it is written to, so that pipe is closed when encrypting is done, fails
     * or cannot be started, and the thread writing the ASiC-E is not left waiting for a reader.
     */
    public Resource createCmsEncryptedAsice(Input input, Reject reject) {
        Pipe encrypted = createASiCE.createAsicePipe(input.getCreateAsicInput(), reject)
            .andThen("Encrypting ASiC-E", (asic, inlet) ->
                createCMS.encrypt(input.getCreateCMSDocumentInput(asic), new OutputStreamResource(inlet)));
        return new PipeResource(encrypted, "Encrypted " + ASIC_DESCRIPTION);
    }

    public void createCmsEncryptedAsice(Input input, WritableResource output) {
        promiseMaker.promise(reject -> {
            createASiCE.createAsicePipe(input.getCreateAsicInput(), reject)
                .andFinally(asic -> createCMS.encrypt(input.getCreateCMSDocumentInput(asic), output));
            return null;
        }).await();
    }

    @Value
    @Builder
    public static class Input {
        Manifest manifest;
        @NonNull
        Stream<? extends AsicEAttachable> documents;
        @NonNull
        X509Certificate certificate;
        AlgorithmIdentifier keyEncryptionScheme;
        @Builder.Default
        ASN1ObjectIdentifier cmsEncryptionAlgorithm = CMSAlgorithm.AES256_CBC;
        @NonNull
        SignatureMethod signatureMethod;
        @NonNull
        SignatureHelper signatureHelper;

        private CreateAsice.Input getCreateAsicInput() {
            return CreateAsice.Input.builder()
                .documents(documents)
                .manifest(manifest)
                .signatureMethod(signatureMethod)
                .signatureHelper(signatureHelper)
                .build();
        }

        private CreateCMSDocument.Input getCreateCMSDocumentInput(InputStream asic) {
            return CreateCMSDocument.Input.builder()
                .resource(new InputStreamResource(asic, ASIC_DESCRIPTION))
                .certificate(certificate)
                .keyEncryptionScheme(keyEncryptionScheme)
                .cmsEncryptionAlgorithm(cmsEncryptionAlgorithm)
                .build();
        }
    }
}
