package io.github.dvchinx.countersign.springai.annotation;

import io.github.dvchinx.countersign.core.policy.InvalidPolicyException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.MergedAnnotation;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.MethodMetadata;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.util.ClassUtils;
import org.springframework.util.StringUtils;

/**
 * Finds annotated tool methods and names their tools the way Spring AI does, for {@link RequiresApprovalPolicies} and
 * {@link ToolPolicyBindings}, so both annotations agree on which tool a method is.
 */
final class ToolMethods {

    private ToolMethods() {}

    /**
     * Visits every method in the packages that carries one of the annotations, reading class files without loading
     * the classes: tool objects are often not beans, and loading every class of an application to look at it would
     * run their static initializers.
     *
     * @param annotation the annotation's simple name, for error messages
     */
    static void scan(
            Collection<String> basePackages,
            ClassLoader classLoader,
            String annotation,
            List<Class<? extends Annotation>> annotationTypes,
            Consumer<MethodMetadata> visitor) {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver(classLoader);
        CachingMetadataReaderFactory readers = new CachingMetadataReaderFactory(resolver);
        for (String basePackage : basePackages) {
            String pattern = "classpath*:" + ClassUtils.convertClassNameToResourcePath(basePackage) + "/**/*.class";
            try {
                for (Resource resource : resolver.getResources(pattern)) {
                    MetadataReader reader = readers.getMetadataReader(resource);
                    for (Class<? extends Annotation> type : annotationTypes) {
                        reader.getAnnotationMetadata()
                                .getAnnotatedMethods(type.getName())
                                .forEach(visitor);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Could not scan package " + basePackage + " for " + annotation, e);
            }
        }
    }

    /** Where a scanned method is, as {@code com.example.BankTools.transfer()}. */
    static String where(MethodMetadata method) {
        return method.getDeclaringClassName() + "." + method.getMethodName() + "()";
    }

    /** Where a method is, as {@code com.example.BankTools.transfer()}. */
    static String where(Class<?> toolClass, Method method) {
        return toolClass.getName() + "." + method.getName() + "()";
    }

    /**
     * The name Spring AI gives a scanned tool method: {@code @Tool(name = ...)}, or the method name.
     *
     * @throws InvalidPolicyException if the method is not a {@code @Tool}
     */
    static String toolName(MethodMetadata method, String annotation) {
        MergedAnnotation<Tool> tool = method.getAnnotations().get(Tool.class);
        if (!tool.isPresent()) {
            throw notATool(annotation, where(method));
        }
        String name = tool.getString("name");
        return StringUtils.hasText(name) ? name : method.getMethodName();
    }

    /**
     * The name Spring AI gives a tool method: {@code @Tool(name = ...)}, or the method name.
     *
     * @throws InvalidPolicyException if the method is not a {@code @Tool}
     */
    static String toolName(Class<?> toolClass, Method method, String annotation) {
        Tool tool = AnnotatedElementUtils.findMergedAnnotation(method, Tool.class);
        if (tool == null) {
            throw notATool(annotation, where(toolClass, method));
        }
        return StringUtils.hasText(tool.name()) ? tool.name() : method.getName();
    }

    private static InvalidPolicyException notATool(String annotation, String where) {
        return new InvalidPolicyException(annotation + " on " + where + " has no effect: the method is not a @Tool");
    }
}
