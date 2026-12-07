package io.github.dvchinx.countersign.autoconfigure;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaMember;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import io.github.dvchinx.countersign.autoconfigure.archfixture.LeakyApi;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Keeps the public API what ADR 0020 says it is: every public type outside a package named {@code internal}, in every
 * published module. An API type must not expose an internal type, or the internal type would become API through it,
 * and every internal package must say that it is not API.
 *
 * <p>Runs in the starter because its test class path holds every published module.
 */
class PublicApiArchitectureTest {

    private static final String ROOT = "io.github.dvchinx.countersign";

    /** The modules published to Maven Central; examples and compatibility tests are not. */
    private static final List<String> PUBLISHED_MODULES = List.of(
            "countersign-core",
            "countersign-spring-ai",
            "countersign-spring-boot-starter",
            "countersign-audit-jdbc",
            "countersign-test");

    private static final ArchRule API_DOES_NOT_EXPOSE_INTERNAL_TYPES = classes()
            .that()
            .resideInAPackage(ROOT + "..")
            .and()
            .resideOutsideOfPackage("..internal..")
            .and()
            .arePublic()
            .should(notExposeInternalTypes())
            .because("a public type outside an internal package is API (ADR 0020), so everything it exposes is too");

    @Test
    void apiTypesDoNotExposeInternalTypes() {
        JavaClasses production = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(ROOT);
        assertThat(production.containPackage(ROOT + ".test"))
                .as("countersign-test is checked")
                .isTrue();
        assertThat(production.containPackage(ROOT + ".audit.jdbc"))
                .as("countersign-audit-jdbc is checked")
                .isTrue();

        API_DOES_NOT_EXPOSE_INTERNAL_TYPES.check(production);
    }

    @Test
    void rejectsAnApiTypeThatExposesAnInternalType() {
        JavaClasses leaky = new ClassFileImporter().importClasses(LeakyApi.class);

        assertThatThrownBy(() -> API_DOES_NOT_EXPOSE_INTERNAL_TYPES.check(leaky))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("LeakyApi.helpers()")
                .hasMessageContaining("InternalHelper")
                .hasMessageNotContaining("hidden()");
    }

    @Test
    void everyInternalPackageSaysItIsNotApi() throws IOException {
        List<Path> internalPackages = new ArrayList<>();
        for (String module : PUBLISHED_MODULES) {
            Path sources = Path.of("..", module, "src", "main");
            try (Stream<Path> paths = Files.walk(sources)) {
                paths.filter(Files::isDirectory)
                        .filter(path -> path.getFileName().toString().equals("internal"))
                        .forEach(internalPackages::add);
            }
        }

        assertThat(internalPackages).as("internal packages found").isNotEmpty();
        for (Path internal : internalPackages) {
            Path packageInfo = internal.resolve("package-info.java");
            assertThat(packageInfo).as("package-info.java in %s", internal).exists();
            assertThat(Files.readString(packageInfo)).as(packageInfo.toString()).contains("Not public API");
        }
    }

    private static ArchCondition<JavaClass> notExposeInternalTypes() {
        return new ArchCondition<>("not expose internal types in public or protected signatures") {
            @Override
            public void check(JavaClass type, ConditionEvents events) {
                List<String> exposures = new ArrayList<>();
                type.getSuperclass().ifPresent(superclass -> collect(type.getName(), superclass, exposures));
                type.getInterfaces().forEach(contract -> collect(type.getName(), contract, exposures));
                for (JavaMember member : type.getMembers()) {
                    if (!member.getModifiers().contains(JavaModifier.PUBLIC)
                            && !member.getModifiers().contains(JavaModifier.PROTECTED)) {
                        continue;
                    }
                    String where = member.getFullName();
                    if (member instanceof JavaField field) {
                        collect(where, field.getType(), exposures);
                    } else if (member instanceof JavaCodeUnit code) {
                        collect(where, code.getReturnType(), exposures);
                        code.getParameterTypes().forEach(parameter -> collect(where, parameter, exposures));
                        code.getExceptionTypes().forEach(thrown -> collect(where, thrown, exposures));
                    }
                }
                for (String exposure : exposures) {
                    events.add(SimpleConditionEvent.violated(type, exposure));
                }
            }
        };
    }

    private static void collect(String where, JavaType type, List<String> exposures) {
        for (JavaClass involved : type.getAllInvolvedRawTypes()) {
            if (involved.getPackageName().matches(".*\\.internal(\\..*)?")) {
                exposures.add(where + " exposes internal type " + involved.getName());
            }
        }
    }
}
