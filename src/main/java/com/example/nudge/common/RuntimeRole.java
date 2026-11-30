package com.example.nudge.common;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Locale;
import java.util.Map;

import org.jetbrains.annotations.NotNull;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Selects work at bean registration rather than starting idle schedulers or listeners. */
public enum RuntimeRole {
    ALL, API, WORKER, TEST;

    @Target({ElementType.TYPE, ElementType.METHOD})
    @Retention(RetentionPolicy.RUNTIME)
    @Conditional(RoleCondition.class)
    public @interface OnRole {
        RuntimeRole value();
    }

    static final class RoleCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, @NotNull AnnotatedTypeMetadata metadata) {
            String configured = context.getEnvironment().getProperty("notify.mode", "all");
            RuntimeRole actual;
            try {
                actual = valueOf(configured.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("notify.mode must be all, api, worker or test", exception);
            }

            Map<String, Object> annotationAttributes = metadata.getAnnotationAttributes(OnRole.class.getName());
            assert annotationAttributes != null;
            Object required = annotationAttributes.get("value");

            return actual == ALL || actual == required;
        }
    }
}
