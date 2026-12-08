package no.difi.meldingsutveksling.domain.sbdh;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.groups.Default;
import jakarta.validation.metadata.ContainerElementTypeDescriptor;
import jakarta.validation.metadata.PropertyDescriptor;
import no.difi.meldingsutveksling.validation.OneOf;
import no.difi.meldingsutveksling.validation.SbdScopeConditionalInstanceIdentifierUuid;
import no.difi.meldingsutveksling.validation.SenderValue;
import org.hibernate.validator.HibernateValidator;
import org.hibernate.validator.HibernateValidatorConfiguration;
import org.hibernate.validator.cfg.ConstraintMapping;
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/// MOVE-5590: `@Valid` on a `Set` is deprecated in Hibernate Validator (HV000271).
/// The SBDH model must cascade via the type argument instead, with the same validation result as before.
class SbdhContainerElementValidationTest {

    private static Validator validator;

    @BeforeAll
    static void setUp() {
        HibernateValidatorConfiguration configuration = Validation.byProvider(HibernateValidator.class)
            .configure()
            .messageInterpolator(new ParameterMessageInterpolator());
        // The real validators for these constraints live outside this module.
        ConstraintMapping mapping = configuration.createConstraintMapping();
        mapping.constraintDefinition(SenderValue.class)
            .includeExistingValidators(false)
            .validatedBy(RejectingSenderValueValidator.class);
        mapping.constraintDefinition(SbdScopeConditionalInstanceIdentifierUuid.class)
            .includeExistingValidators(false)
            .validatedBy(AcceptingScopeValidator.class);
        mapping.constraintDefinition(OneOf.class)
            .includeExistingValidators(false)
            .validatedBy(AcceptingOneOfValidator.class);
        validator = configuration.addMapping(mapping).buildValidatorFactory().getValidator();
    }

    @ParameterizedTest
    @CsvSource({
        "StandardBusinessDocumentHeader, sender",
        "StandardBusinessDocumentHeader, receiver",
        "BusinessScope, scope",
        "Scope, scopeInformation",
        "Manifest, manifestItem",
        "Partner, contactInformation",
    })
    void setPropertiesCascadeOnTypeArgumentAndNotOnContainer(String className, String property) throws ClassNotFoundException {
        Class<?> type = Class.forName(StandardBusinessDocumentHeader.class.getPackageName() + "." + className);
        PropertyDescriptor descriptor = validator.getConstraintsForClass(type).getConstraintsForProperty(property);

        assertThat(descriptor).isNotNull();
        assertThat(descriptor.isCascaded()).as("@Valid on the container").isFalse();
        assertThat(descriptor.getGroupConversions()).as("@ConvertGroup on the container").isEmpty();
        assertThat(descriptor.getConstrainedContainerElementTypes())
            .singleElement()
            .extracting(ContainerElementTypeDescriptor::isCascaded)
            .isEqualTo(true);
    }

    @ParameterizedTest
    @CsvSource({
        "sender, no.difi.meldingsutveksling.validation.group.ValidationGroups$Partner$Sender",
        "receiver, no.difi.meldingsutveksling.validation.group.ValidationGroups$Partner$Receiver",
    })
    void senderAndReceiverConvertGroupOnTypeArgument(String property, Class<?> group) {
        ContainerElementTypeDescriptor element = validator.getConstraintsForClass(StandardBusinessDocumentHeader.class)
            .getConstraintsForProperty(property)
            .getConstrainedContainerElementTypes()
            .iterator().next();

        assertThat(element.getGroupConversions())
            .singleElement()
            .satisfies(conversion -> {
                assertThat(conversion.getFrom()).isEqualTo(Default.class);
                assertThat(conversion.getTo()).isEqualTo(group);
            });
    }

    @Test
    void senderValueIsValidatedForSenderOnly() {
        StandardBusinessDocumentHeader header = new StandardBusinessDocumentHeader();
        header.getSender().add(partner("0192:111111111"));
        header.getReceiver().add(partner("0192:222222222"));

        assertThat(violationPaths(header))
            .contains("sender[].identifier.value")
            .doesNotContain("receiver[].identifier.value");
    }

    @Test
    void partnerContactInformationIsCascaded() {
        Partner sender = partner("0192:111111111");
        sender.getContactInformation().add(new ContactInformation());
        StandardBusinessDocumentHeader header = new StandardBusinessDocumentHeader();
        header.getSender().add(sender);

        assertThat(violationPaths(header)).contains("sender[].contactInformation[].contact");
    }

    @Test
    void manifestItemsAreCascaded() {
        Manifest manifest = new Manifest();
        manifest.getManifestItem().add(new ManifestItem());
        StandardBusinessDocumentHeader header = new StandardBusinessDocumentHeader();
        header.setManifest(manifest);

        assertThat(violationPaths(header))
            .contains("manifest.manifestItem[].mimeTypeQualifierCode", "manifest.manifestItem[].uniformResourceIdentifier");
    }

    @Test
    void businessScopeScopesAreCascaded() {
        BusinessScope businessScope = new BusinessScope();
        businessScope.getScope().add(new Scope());
        StandardBusinessDocumentHeader header = new StandardBusinessDocumentHeader();
        header.setBusinessScope(businessScope);

        assertThat(violationPaths(header)).contains("businessScope.scope[].type");
    }

    private static Partner partner(String identifier) {
        PartnerIdentification identification = new PartnerIdentification();
        identification.setValue(identifier);
        identification.setAuthority("iso6523-actorid-upis");
        Partner partner = new Partner();
        partner.setIdentifier(identification);
        return partner;
    }

    private static Set<String> violationPaths(Object bean) {
        return validator.validate(bean).stream()
            .map(ConstraintViolation::getPropertyPath)
            .map(Object::toString)
            .collect(Collectors.toSet());
    }

    public static class RejectingSenderValueValidator implements ConstraintValidator<SenderValue, String> {
        @Override
        public boolean isValid(String value, ConstraintValidatorContext context) {
            return false;
        }
    }

    public static class AcceptingScopeValidator implements ConstraintValidator<SbdScopeConditionalInstanceIdentifierUuid, Scope> {
        @Override
        public boolean isValid(Scope value, ConstraintValidatorContext context) {
            return true;
        }
    }

    public static class AcceptingOneOfValidator implements ConstraintValidator<OneOf, Object> {
        @Override
        public boolean isValid(Object value, ConstraintValidatorContext context) {
            return true;
        }
    }
}
