package com.tip.scoring;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Architecture rules enforced as build failures rather than review conventions.
 *
 * <p>The headline rule is the label-leakage guard. {@code RawTransaction} carries
 * {@code labelIsFraud} through the whole pipeline so that offline evaluation can join predictions
 * back to ground truth — but the scoring path must never read it. If it did, the model would score
 * using the answer, offline metrics would look extraordinary, and nothing would fail. That is the
 * most embarrassing possible outcome for a fraud project and the hardest to notice by reading code.
 *
 * <p>A comment saying "do not use this field" is worth nothing. A compiler-adjacent rule that
 * fails the build is worth a great deal, and it costs about ten lines.
 */
class ArchitectureTest {

    private static JavaClasses scoringClasses;

    @BeforeAll
    static void importClasses() {
        scoringClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.tip.scoring");
    }

    @Test
    @DisplayName("no scoring class may read the fraud label")
    void scoringNeverReadsTheLabel() {
        // Covers the Avro accessor and any hand-rolled equivalent.
        ArchRule rule = noClasses()
                .should().callMethodWhere(
                        com.tngtech.archunit.core.domain.JavaCall.Predicates.target(
                                com.tngtech.archunit.core.domain.properties.HasName.Predicates
                                        .nameMatching(".*[lL]abelIsFraud.*")))
                .because("the scoring path must never see ground truth; reading it would make "
                        + "offline metrics look extraordinary while nothing failed");

        rule.check(scoringClasses);
    }

    @Test
    @DisplayName("no scoring class may access a field named after the label")
    void scoringNeverAccessesTheLabelField() {
        ArchRule rule = noClasses()
                .should().accessField(
                        com.tip.avro.RawTransaction.class, "labelIsFraud")
                .because("ground truth must not reach the model, even by direct field access")
                .allowEmptyShould(true);

        rule.check(scoringClasses);
    }

    @Test
    @DisplayName("feature assembly does not depend on ONNX Runtime")
    void featureAssemblyIsIndependentOfTheRuntime() {
        // Keeps the two halves of the parity story separable: the assembler can
        // be unit-tested and reasoned about without loading a model, and a
        // runtime upgrade cannot silently change feature values.
        ArchRule rule = noClasses()
                .that().resideInAPackage("com.tip.scoring.features..")
                .should().dependOnClassesThat().resideInAPackage("ai.onnxruntime..")
                .because("feature assembly is spec-driven and must stay testable without a model")
                .allowEmptyShould(true);

        rule.check(scoringClasses);
    }

    @Test
    @DisplayName("the feature spec does not depend on Spring")
    void specIsFrameworkIndependent() {
        // The spec is the cross-language contract. Keeping it free of framework
        // types means it can be loaded by a test, a CLI, or another service
        // without dragging a container along.
        ArchRule rule = noClasses()
                .that().resideInAPackage("com.tip.scoring.spec..")
                .should().dependOnClassesThat().resideInAPackage("org.springframework..")
                .because("the serving contract must be loadable without a Spring context")
                .allowEmptyShould(true);

        rule.check(scoringClasses);
    }
}
